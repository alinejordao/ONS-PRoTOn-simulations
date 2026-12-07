package ons.ra;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;

import ons.*;
import ons.util.WeightedGraph;
import ons.util.YenKSP;
import ra.monitoring.ComponentState;
import ra.monitoring.FailureCentralityCalculator;
import ra.monitoring.Observation;
import ra.monitoring.Probe;
import ra.monitoring.ProbeResult;

/**
 * Algoritmo de roteamento e recuperação inspirado no PRoTOn e adaptado ao
 * ONS/EON.
 *
 * A adaptação preserva a semântica óptica do ONS (KSP, modulação, espectro,
 * slots e lightpaths) e utiliza as ideias do PRoTOn para monitoramento
 * progressivo, observações end-to-end, Failure Centrality e Monitor Placement.
 *
 * Separação metodológica fundamental:
 *
 * {@code fullGraph}: topologia nominal/estrutural, sem estado pós-falha;
 * {@code knownGraph}: conhecimento parcial adquirido pelo algoritmo;
 * {@code postFailureGraph}: estado físico real do simulador após o desastre.
 *
 *
 * O {@code postFailureGraph} não pode ser usado para selecionar probes,
 * monitores ou rotas de recuperação. Seu uso é restrito à execução física
 * simulada de probes e a diagnósticos de validação que não alteram decisões.
 */
public class PRoTOn_ONS implements RA {

    private ControlPlaneForRA cp;

    /**
     * Topologia nominal/estrutural da rede.
     */
    private WeightedGraph fullGraph;

    /**
     * Visão parcial e evolutiva da rede conhecida pelo algoritmo.
     */
    private WeightedGraph knownGraph;

    /**
     * Estado físico real da rede após o desastre.
     *
     * Não representa conhecimento do algoritmo. É consultado somente para
     * produzir o resultado físico de probes e em diagnósticos
     * offline/experimentais.
     */
    private WeightedGraph postFailureGraph;

    /**
     * Estado de conhecimento de cada enlace: UNKNOWN, KNOWN_WORKING ou
     * KNOWN_FAILED.
     */
    private Map<Integer, ComponentState> linkStates;

    /**
     * Histórico de probes executados durante a recuperação.
     */
    private List<Probe> probes;

    /**
     * Observações produzidas pelos probes.
     */
    private List<Observation> observations;

    /**
     * Endpoints distintos das demandas lógicas afetadas.
     */
    private Set<Integer> initialMonitors;

    /**
     * Monitores adicionais escolhidos pelo Monitor Placement.
     */
    private Set<Integer> additionalMonitors;

    /**
     * União de monitores iniciais e adicionais atualmente ativos.
     */
    private Set<Integer> activeMonitors;

    /**
     * Orçamento experimental Δ de monitores adicionais.
     */
    private int additionalMonitorBudget = 0;

    /**
     * Parcela de Δ ainda disponível para novas ativações.
     */
    private int monitorBudgetResidual;

    /**
     * Probabilidade a priori de falha de um enlace para o cenário experimental.
     *
     * Representa conhecimento prévio configurado antes da execução e nunca deve
     * ser calculado a partir de {@code DisasterArea} ou
     * {@code postFailureGraph} durante a simulação.
     *
     * O valor é recebido do XML por {@link #setParameters(Map)}.
     */
    private double scenarioPrior = 0.0;

    /**
     * Calculador da Failure Centrality.
     */
    private FailureCentralityCalculator failureCentralityCalculator;

    /**
     * Parâmetro k do termo T2 da Failure Centrality.
     */
    private double failureCentralityK = 10.0;

    @Override
    public void simulationInterface(ControlPlaneForRA cp) {

        this.cp = cp;
        this.fullGraph = cp.getPT().getWeightedGraph();

        this.linkStates = new HashMap<>();
        this.probes = new ArrayList<>();
        this.observations = new ArrayList<>();

        this.initialMonitors = new HashSet<>();
        this.additionalMonitors = new HashSet<>();
        this.activeMonitors = new HashSet<>();

        /*
     * setParameters() e chamado antes de simulationInterface().
     * Portanto, additionalMonitorBudget ja contem o valor
     * configurado no XML e nao deve ser sobrescrito aqui.
         */
        this.monitorBudgetResidual = this.additionalMonitorBudget;

        this.failureCentralityCalculator
                = new FailureCentralityCalculator();
    }

    @Override
    public void setParameters(Map<String, String> parameters) {

        if (parameters == null) {
            System.out.println(
                    "[FC-CONFIG] Nenhum parametro RA recebido. "
                    + "scenarioPrior=" + scenarioPrior
                    + " | additionalMonitorBudget=" + additionalMonitorBudget
            );
            return;
        }

        String priorValue = parameters.get("prior");

        if (priorValue != null && !priorValue.trim().isEmpty()) {

            try {

                double parsedPrior
                        = Double.parseDouble(priorValue.trim());

                if (parsedPrior < 0.0 || parsedPrior > 1.0) {
                    throw new IllegalArgumentException(
                            "O parametro prior deve estar entre 0 e 1."
                    );
                }

                this.scenarioPrior = parsedPrior;

            } catch (NumberFormatException e) {

                throw new IllegalArgumentException(
                        "Valor invalido para o parametro prior: "
                        + priorValue,
                        e
                );
            }
        }

        String monitorBudgetValue
                = parameters.get("additionalMonitorBudget");

        if (monitorBudgetValue != null
                && !monitorBudgetValue.trim().isEmpty()) {

            try {

                int parsedMonitorBudget
                        = Integer.parseInt(monitorBudgetValue.trim());

                if (parsedMonitorBudget < 0) {
                    throw new IllegalArgumentException(
                            "O parametro additionalMonitorBudget "
                            + "deve ser maior ou igual a 0."
                    );
                }

                this.additionalMonitorBudget
                        = parsedMonitorBudget;

            } catch (NumberFormatException e) {

                throw new IllegalArgumentException(
                        "Valor invalido para o parametro "
                        + "additionalMonitorBudget: "
                        + monitorBudgetValue,
                        e
                );
            }
        }

        System.out.println(
                "[FC-CONFIG] scenarioPrior="
                + scenarioPrior
                + " | additionalMonitorBudget="
                + additionalMonitorBudget
        );
    }

    private boolean activateAdditionalMonitor(int nodeId) {

        if (monitorBudgetResidual <= 0) {
            return false;
        }

        if (activeMonitors.contains(nodeId)) {
            return false;
        }

        additionalMonitors.add(nodeId);
        activeMonitors.add(nodeId);
        monitorBudgetResidual--;

        return true;
    }

    /* ============================================================
     * MONITORING - ESTADO E OBSERVACAO DA REDE
     * ============================================================ */
    /**
     * Inicializa o estado de conhecimento dos enlaces da topologia.
     *
     * Neste momento, todos os enlaces começam como UNKNOWN. O estado representa
     * o conhecimento do algoritmo sobre o componente, e não o estado físico
     * real da rede.
     */
    private void initializeComponentStates() {

        linkStates.clear();

        PhysicalTopology pt = cp.getPT();

        int numNodes = pt.getNumNodes();
        int totalLinks = 0;

        for (int i = 0; i < numNodes; i++) {
            for (int j = 0; j < numNodes; j++) {

                Link link = pt.getLink(i, j);

                if (link != null) {
                    linkStates.put(link.getID(), ComponentState.UNKNOWN);
                    totalLinks++;
                }
            }
        }

        System.out.println(
                "[MONITORING] Component states initialized: "
                + totalLinks
                + " links marked as UNKNOWN."
        );
    }

    /**
     * Executa um probe sobre o estado fisico real da rede.
     *
     * O algoritmo conhece apenas o resultado final WORKING/FAILED. A
     * verificacao enlace a enlace contra o postFailureGraph representa apenas o
     * "oraculo" interno da simulacao.
     */
    private ProbeResult executeProbe(Probe probe) {

        int[] pathNodes = probe.getPathNodes();

        if (pathNodes == null || pathNodes.length < 2) {
            probe.setResult(ProbeResult.FAILED);
            return ProbeResult.FAILED;
        }

        for (int i = 0; i < pathNodes.length - 1; i++) {

            int src = pathNodes[i];
            int dst = pathNodes[i + 1];

            if (!postFailureGraph.isEdge(src, dst)) {
                probe.setResult(ProbeResult.FAILED);
                return ProbeResult.FAILED;
            }
        }

        probe.setResult(ProbeResult.WORKING);
        return ProbeResult.WORKING;
    }

    /**
     * Converte o resultado de um probe em uma observacao.
     *
     * WORKING: todos os enlaces do caminho sao confirmados como operacionais.
     *
     * FAILED: os enlaces ainda desconhecidos do caminho sao registrados como
     * pertencentes a um failed probe path, sem marca-los individualmente como
     * KNOWN_FAILED.
     */
    private Observation createObservation(Probe probe) {

        ProbeResult result = probe.getResult();
        int[] pathLinks = probe.getPathLinks();

        if (result == ProbeResult.WORKING) {

            int[] confirmed = pathLinks.clone();

            for (int linkId : confirmed) {
                linkStates.put(linkId, ComponentState.KNOWN_WORKING);
            }

            return new Observation(
                    probe,
                    result,
                    confirmed,
                    new int[0],
                    probe.getIteration()
            );
        }

        ArrayList<Integer> unknownLinks = new ArrayList<>();

        for (int linkId : pathLinks) {

            ComponentState state = linkStates.get(linkId);

            if (state == ComponentState.UNKNOWN) {
                unknownLinks.add(linkId);
            }
        }

        int[] failedPathLinks = new int[unknownLinks.size()];

        for (int i = 0; i < unknownLinks.size(); i++) {
            failedPathLinks[i] = unknownLinks.get(i);
        }

        return new Observation(
                probe,
                result,
                new int[0],
                failedPathLinks,
                probe.getIteration()
        );
    }

    /**
     * Executa o probe inicial de bootstrap usando o primeiro fluxo
     * interrompido.
     *
     * <p>
     * Os endpoints desse fluxo pertencem ao conjunto de monitores iniciais. A
     * seleção do caminho usa somente {@code fullGraph}; o estado físico real é
     * consultado apenas por {@link #executeProbe(Probe)} para produzir
     * WORKING/FAILED. Este comportamento é mantido por compatibilidade com a
     * versão já validada experimentalmente e deve ser reavaliado apenas em uma
     * etapa metodológica específica, não durante limpeza de código.
     */
    private void runInitialMonitoringTest(List<Flow> interrupted) {

        if (interrupted == null || interrupted.isEmpty()) {
            System.out.println("[MONITORING] Nenhum fluxo interrompido para teste de probe.");
            return;
        }

        Flow f = interrupted.get(0);

        ArrayList<Integer>[] paths = YenKSP.kShortestPaths(
                fullGraph,
                f.getSource(),
                f.getDestination(),
                1
        );

        if (paths == null
                || paths.length == 0
                || paths[0] == null
                || paths[0].isEmpty()) {

            System.out.println("[MONITORING] Nenhum caminho encontrado para probe de teste.");
            return;
        }

        int[] nodes = convertIntegers(paths[0]);
        int[] links = new int[nodes.length - 1];

        for (int i = 0; i < nodes.length - 1; i++) {
            links[i] = cp.getPT()
                    .getLink(nodes[i], nodes[i + 1])
                    .getID();
        }

        Probe probe = new Probe(
                f.getSource(),
                f.getDestination(),
                nodes,
                links,
                0
        );

        probes.add(probe);

        ProbeResult result = executeProbe(probe);

        Observation observation = createObservation(probe);
        observations.add(observation);

        System.out.println(
                "[MONITORING] Probe "
                + probe.getSourceMonitor()
                + " -> "
                + probe.getDestinationMonitor()
                + " result="
                + result
                + " links="
                + links.length
        );

        System.out.println(
                "[MONITORING] Confirmed working links="
                + observation.getWorkingLinksConfirmed().length
                + " | Failed path links="
                + observation.getFailedPathLinks().length
        );
    }

    /**
     * Calcula a Failure Centrality a partir das observacoes reais produzidas
     * pelos probes.
     *
     * Nesta etapa o calculo e apenas diagnostico:
     *
     * - NAO altera knownGraph; - NAO altera ComponentState; - NAO interfere na
     * recuperacao.
     *
     * T1, Rv, T2 e FC sao calculados e resumidos no log.
     */
    private void calculateFailureCentralityDiagnostics() {

        if (observations == null || observations.isEmpty()) {
            System.out.println(
                    "[FC] Nenhuma observacao disponivel para calculo."
            );
            return;
        }

        /*
         * Consideramos somente enlaces presentes em failed paths,
         * pois sao os componentes sobre os quais existe evidencia
         * de falha produzida pelos probes.
         */
        Set<Integer> candidateLinks
                = new HashSet<>();

        for (Observation observation : observations) {

            if (observation.getResult() != ProbeResult.FAILED) {
                continue;
            }

            int[] failedPathLinks
                    = observation.getFailedPathLinks();

            if (failedPathLinks == null) {
                continue;
            }

            for (int linkId : failedPathLinks) {
                candidateLinks.add(linkId);
            }
        }

        System.out.println(
                "[FC] Iniciando calculo diagnostico. "
                + "Observacoes=" + observations.size()
                + " | enlaces candidatos=" + candidateLinks.size()
                + " | prior=" + scenarioPrior
                + " | k=" + failureCentralityK
        );
        int evaluatedLinks = 0;
        int deterministicCandidates = 0;

        double maxT1 = 0.0;
        double maxRv = 0.0;
        double maxT2 = 0.0;
        double maxFc = 0.0;

        for (int linkId : candidateLinks) {

            double t1
                    = failureCentralityCalculator.calculateT1(
                            linkId,
                            linkStates,
                            observations
                    );

            double rv
                    = failureCentralityCalculator.calculateRv(
                            linkId,
                            linkStates,
                            observations
                    );

            double t2
                    = failureCentralityCalculator.calculateT2(
                            rv,
                            scenarioPrior,
                            failureCentralityK
                    );

            double fc
                    = failureCentralityCalculator.calculateFailureCentrality(
                            linkId,
                            linkStates,
                            observations,
                            scenarioPrior,
                            failureCentralityK
                    );

            evaluatedLinks++;

            if (t1 == 1.0) {
                deterministicCandidates++;
            }

            maxT1 = Math.max(maxT1, t1);
            maxRv = Math.max(maxRv, rv);
            maxT2 = Math.max(maxT2, t2);
            maxFc = Math.max(maxFc, fc);

            /*
            System.out.println(
                "[FC] link=" + linkId
                + " state=" + linkStates.get(linkId)
                + " T1=" + t1
                + " Rv=" + rv
                + " T2=" + t2
                + " FC=" + fc
            );
             */
        }

        System.out.println(
                "[FC-SUMMARY] evaluatedLinks=" + evaluatedLinks
                + " | deterministicT1=" + deterministicCandidates
                + " | maxT1=" + maxT1
                + " | maxRv=" + maxRv
                + " | maxT2=" + maxT2
                + " | maxFC=" + maxFc
        );
    }

    /**
     * Aplica apenas inferencias deterministicas de falha.
     *
     * Nesta etapa: - altera ComponentState somente quando T1 == 1.0; - NAO
     * altera knownGraph; - NAO usa FC probabilistica intermediaria para
     * confirmar falha.
     */
    private void applyDeterministicFailureInferences() {

        if (observations == null || observations.isEmpty()) {
            return;
        }

        Set<Integer> candidateLinks
                = new HashSet<>();

        for (Observation observation : observations) {

            if (observation.getResult() != ProbeResult.FAILED) {
                continue;
            }

            int[] failedPathLinks
                    = observation.getFailedPathLinks();

            if (failedPathLinks == null) {
                continue;
            }

            for (int linkId : failedPathLinks) {
                candidateLinks.add(linkId);
            }
        }

        for (int linkId : candidateLinks) {

            if (linkStates.get(linkId) != ComponentState.UNKNOWN) {
                continue;
            }

            double t1
                    = failureCentralityCalculator.calculateT1(
                            linkId,
                            linkStates,
                            observations
                    );

            if (t1 == 1.0) {
                linkStates.put(
                        linkId,
                        ComponentState.KNOWN_FAILED
                );

                System.out.println(
                        "[FC-INFERENCE] link="
                        + linkId
                        + " -> KNOWN_FAILED"
                );
            }
        }
    }

    /**
     * Atualiza o knownGraph usando apenas conhecimento confirmado pelo
     * mecanismo de monitoramento.
     *
     * Nesta etapa: - KNOWN_WORKING pode ser adicionado ao knownGraph; -
     * KNOWN_FAILED nao e adicionado; - UNKNOWN nao altera o knownGraph; - NAO
     * consulta postFailureGraph para decidir conhecimento.
     */
    private boolean updateKnownGraphFromComponentStates() {

        boolean learnedSomething = false;
        int confirmedWorking = 0;
        int addedToKnownGraph = 0;

        PhysicalTopology pt = cp.getPT();
        int nodes = pt.getNumNodes();

        for (int i = 0; i < nodes; i++) {
            for (int j = 0; j < nodes; j++) {

                Link link = pt.getLink(i, j);

                if (link == null) {
                    continue;
                }

                int linkId = link.getID();

                if (linkStates.get(linkId) == ComponentState.KNOWN_WORKING) {

                    confirmedWorking++;

                    if (!knownGraph.isEdge(i, j)) {

                        knownGraph.addEdge(
                                i,
                                j,
                                link.getWeight()
                        );

                        addedToKnownGraph++;
                        learnedSomething = true;

                        System.out.println(
                                "[FC-KNOWLEDGE] enlace confirmado operacional: "
                                + i + " -> " + j
                                + " | link=" + linkId
                        );
                    }
                }
            }
        }

        System.out.println(
                "[FC-KNOWLEDGE] KNOWN_WORKING="
                + confirmedWorking
                + " | adicionados ao knownGraph="
                + addedToKnownGraph
        );

        return learnedSomething;
    }

    /* ============================================================
     * ETAPA 01 - ROTEAMENTO NORMAL DE FLUXOS
     * ============================================================ */
    @Override
    public void flowArrival(Flow flow) {

        // Roteamento baseline para fluxos novos: usa KSP com K = 1.
        int K = 1;

        ArrayList<Integer>[] paths = YenKSP.kShortestPaths(
                fullGraph,
                flow.getSource(),
                flow.getDestination(),
                K
        );

        if (paths == null || paths.length == 0 || paths[0] == null) {
            cp.blockFlow(flow.getID());
            return;
        }

        boolean accepted = tryRerouteAndRestore(flow, paths);

        if (!accepted) {
            cp.blockFlow(flow.getID());
        }
    }

    @Override
    public void flowDeparture(long id) {
        // Nenhuma ação específica nesta versão.
    }

    /* ============================================================
     * ETAPA 02 - ENTRADA DO DESASTRE E PREPARAÇÃO DA RECUPERAÇÃO
     * ============================================================ */
    @Override
    public void disasterArrival(DisasterArea area) {

        System.out.println("[ETAPA 02] Desastre detectado. Preparando recuperacao progressiva.");

        /*
         * Reinicia o estado lógico associado ao desastre corrente.
         * O orçamento adicional é um parâmetro do experimento; o residual volta a Δ.
         */
        probes.clear();
        observations.clear();
        initialMonitors.clear();
        additionalMonitors.clear();
        activeMonitors.clear();
        monitorBudgetResidual = additionalMonitorBudget;

        // Constrói o grafo pós-falha removendo enlaces interrompidos.
        this.postFailureGraph = buildPostFailureGraph(cp.getPT());

        // Inicializa o estado conhecido dos enlaces para o mecanismo de monitoramento.
        // Neste momento, todos os enlaces começam como UNKNOWN.
        initializeComponentStates();

        // Inicializa o knownGraph vazio, sem conhecimento prévio do estado pós-falha.
        // Enlaces entram somente quando confirmados como KNOWN_WORKING.
        this.knownGraph = buildInitialKnownGraph(cp.getPT());

        // Obtém os fluxos interrompidos pelo desastre.
        List<Flow> interrupted = new ArrayList<>(cp.getInteruptedFlows());
        System.out.println("[ETAPA 02] Fluxos interrompidos: " + interrupted.size());

        Set<String> affectedDemandPairs = new HashSet<>();

        for (Flow f : interrupted) {
            int src = f.getSource();
            int dst = f.getDestination();

            // Normaliza o par para que A-B e B-A representem
            // a mesma demanda logica entre dois endpoints.
            int first = Math.min(src, dst);
            int second = Math.max(src, dst);

            affectedDemandPairs.add(first + "-" + second);

            initialMonitors.add(src);
            initialMonitors.add(dst);
        }

        activeMonitors.clear();
        activeMonitors.addAll(initialMonitors);

        Map<Integer, Integer> monitorUtility
                = computeMonitorUtility(interrupted);

        System.out.println(
                "[MONITOR-UTILITY] candidates="
                + monitorUtility.size()
                + " | utility="
                + monitorUtility
        );

        int bestMonitorCandidate
                = selectBestMonitorCandidate(monitorUtility);

        int bestMonitorUtility
                = bestMonitorCandidate >= 0
                        ? monitorUtility.get(bestMonitorCandidate)
                        : -1;

        System.out.println(
                "[MONITOR-CANDIDATE] node="
                + bestMonitorCandidate
                + " | utility="
                + bestMonitorUtility
        );

        System.out.println(
                "[MONITOR-PLACEMENT] affectedFlows=" + interrupted.size()
                + " | logicalDemands=" + affectedDemandPairs.size()
                + " | initialMonitors=" + initialMonitors.size()
                + " | activeMonitors=" + activeMonitors.size()
                + " | additionalBudget=" + additionalMonitorBudget
                + " | residualBudget=" + monitorBudgetResidual
                + " | initialMonitorNodes=" + initialMonitors
                + " | additionalMonitorNodes=" + additionalMonitors
                + " | activeMonitorNodes=" + activeMonitors
        );

        // Executa o probe inicial de bootstrap da versão atualmente validada.
        runInitialMonitoringTest(interrupted);
        calculateFailureCentralityDiagnostics();
        applyDeterministicFailureInferences();
        updateKnownGraphFromComponentStates();

        // Separa fluxos críticos e não críticos.
        // Nesta versão inicial, todos os fluxos interrompidos são tratados como críticos.
        List<Flow> criticalFlows = selectCriticalFlows(interrupted);
        List<Flow> nonCriticalFlows = selectNonCriticalFlows(interrupted);

        // Aplica a recuperação progressiva.
        progressiveRecovery(this.postFailureGraph, criticalFlows, nonCriticalFlows);

    }

    @Override
    public void disasterDeparture() {
        // Nenhuma ação específica nesta versão.
    }

    /* ============================================================
     * ETAPA 03 - TRATAMENTO DE FLUXOS ATRASADOS
     * ============================================================ */
    @Override
    public void delayedFlowDeparture(Flow f) {
        // Nenhuma ação específica nesta versão.
    }

    @Override
    public void delayedFlowArrival(Flow f) {
        System.out.println("[ETAPA 03] Tratando fluxo atrasado ID=" + f.getID());

        /*
     * Fluxos atrasados nao recebem conhecimento perfeito do estado fisico
     * pos-falha.
     *
     * O roteamento utiliza apenas a topologia nominal (fullGraph),
     * preservando a separacao entre:
     *
     * - conhecimento do algoritmo;
     * - estado fisico real da rede.
     *
     * Caso a rota escolhida atravesse um enlace fisicamente interrompido,
     * o ControlPlane rejeitara a alocacao durante a tentativa de acceptFlow().
     *
     * Nesta versao, o PRoTOn_ONS nao chama cp.delayFlow() diretamente;
     * portanto este callback permanece como tratamento compatível com
     * a interface RA, sem interferir no ciclo principal de recuperacao.
         */
        int K = 1;

        ArrayList<Integer>[] paths = YenKSP.kShortestPaths(
                fullGraph,
                f.getSource(),
                f.getDestination(),
                K
        );

        boolean restored = tryRerouteAndRestore(f, paths);

        if (!restored) {
            cp.dropFlow(f);
            f.updateTransmittedBw();
        }
    }


    /* ============================================================
     * ETAPA 04 - CONSTRUÇÃO DO GRAFO PÓS-FALHA
     * ============================================================ */
    /**
     * Constrói um grafo pós-falha contendo apenas enlaces disponíveis.
     *
     * Diferença importante em relação a uma implementação ingênua: - Enlaces
     * interrompidos NÃO são adicionados ao grafo. - Isso evita que o KSP tente
     * usar enlaces quebrados com peso infinito.
     */
    private WeightedGraph buildPostFailureGraph(PhysicalTopology pt) {
        System.out.println("[ETAPA 04] Construindo grafo pos-falha.");

        int nodes = pt.getNumNodes();
        WeightedGraph g = new WeightedGraph(nodes);

        for (int i = 0; i < nodes; i++) {
            for (int j = 0; j < nodes; j++) {
                if (pt.hasLink(i, j)) {
                    EONLink link = (EONLink) pt.getLink(i, j);

                    if (!link.isIsInterupted()) {
                        g.addEdge(i, j, link.getWeight());
                    }
                }
            }
        }

        return g;
    }

    /**
     * Constroi a visao inicial de conhecimento da rede.
     *
     * A visao inicial nao recebe informacao do estado real pos-falha.
     *
     * Nesta etapa: - nenhum enlace e conhecido inicialmente; - enlaces somente
     * entram no knownGraph quando forem confirmados como KNOWN_WORKING pelo
     * monitoramento; - nao consulta isIsInterupted(); - nao utiliza
     * probabilidade aleatoria de conhecimento inicial; - nao consulta
     * postFailureGraph.
     */
    private WeightedGraph buildInitialKnownGraph(PhysicalTopology pt) {

        System.out.println(
                "[ETAPA 04] Construindo knownGraph inicial sem conhecimento previo dos enlaces."
        );

        int nodes = pt.getNumNodes();

        WeightedGraph g = new WeightedGraph(nodes);

        System.out.println(
                "[ETAPA 04] knownGraph inicial construido: 0 enlaces conhecidos."
        );

        return g;
    }

    /* ============================================================
     * ETAPA 05 - CLASSIFICAÇÃO DE FLUXOS
     * ============================================================ */
    private List<Flow> selectCriticalFlows(List<Flow> interrupted) {
        System.out.println("[ETAPA 05] Classificando fluxos interrompidos.");

        List<Flow> critical = new ArrayList<>();

        for (Flow f : interrupted) {
            // Nesta versão, todos os fluxos interrompidos são críticos.
            // Futuramente, pode-se filtrar por classe de serviço, SLA ou prioridade.
            critical.add(f);
        }

        return critical;
    }

    private List<Flow> selectNonCriticalFlows(List<Flow> interrupted) {
        // Nesta versão, nenhum fluxo é tratado como não crítico.
        return new ArrayList<>();
    }

    /* ============================================================
     * ETAPA 06 - RECUPERAÇÃO PROGRESSIVA
     * ============================================================ */
    private void progressiveRecovery(WeightedGraph postGraph,
            List<Flow> criticalFlows,
            List<Flow> nonCriticalFlows) {

        System.out.println("[ETAPA 06] Iniciando recuperacao progressiva.");

        // Primeiro restaura fluxos críticos.
        restoreCriticalFlows(postGraph, criticalFlows);

        // Futuramente, fluxos não críticos podem ser restaurados em política best effort.
        restoreNonCriticalFlows(postGraph, nonCriticalFlows);
    }

    /**
     * Calcula um score para priorização dos fluxos.
     *
     * O score combina: - benefício: banda requisitada pelo fluxo; - custo:
     * distância/peso do menor caminho; - número de hops; - disponibilidade de
     * slots ao longo da rota.
     *
     * Essa função aproxima a ideia PRoTOn-like de priorizar recuperações com
     * melhor relação benefício/custo.
     */
    private double computeScore(Flow f, WeightedGraph g) {
        double benefit = f.getBwReq();

        ArrayList<Integer>[] paths = YenKSP.kShortestPaths(
                g,
                f.getSource(),
                f.getDestination(),
                1
        );

        if (paths == null || paths.length == 0 || paths[0] == null) {
            return 0;
        }

        int[] nodes = convertIntegers(paths[0]);

        double cost = 0;
        int hops = nodes.length - 1;
        double slotAvailability = 0;

        for (int i = 0; i < nodes.length - 1; i++) {
            int linkId = cp.getPT().getLink(nodes[i], nodes[i + 1]).getID();

            cost += cp.getPT().getLink(linkId).getWeight();

            // Proxy de disponibilidade espectral: soma dos slots livres nos enlaces da rota.
            slotAvailability += ((EONLink) cp.getPT().getLink(linkId)).getAvaiableSlots();
        }

        if (cost == 0) {
            return 0;
        }

        // Normalizações simples.
        double normCost = 1.0 / cost;
        double normHops = 1.0 / (hops + 1);
        double normSlots = slotAvailability;

        // Pesos ajustáveis para composição do score.
        double alpha = 0.5; // peso do benefício/custo
        double beta = 0.3;  // peso do número de hops
        double gamma = 0.2; // peso da disponibilidade de slots

        return alpha * (benefit * normCost)
                + beta * normHops
                + gamma * normSlots;
    }

    /**
     * Calcula a utilidade dos candidatos a monitor adicional.
     *
     * Para cada demanda logica pendente, considera ate K=10 caminhos candidatos
     * no fullGraph. Um no recebe uma unidade de utilidade para cada caminho
     * candidato do qual participa.
     *
     * Demandas src-dst repetidas sao agregadas logicamente.
     *
     * O estado fisico pos-falha NAO e consultado aqui.
     */
    private Map<Integer, Integer> computeMonitorUtility(List<Flow> pending) {

        Map<Integer, Integer> utility = new HashMap<>();

        if (pending == null || pending.isEmpty()) {
            return utility;
        }

        Set<String> processedDemandPairs = new HashSet<>();

        final int K = 10;

        for (Flow f : pending) {

            int src = f.getSource();
            int dst = f.getDestination();

            int first = Math.min(src, dst);
            int second = Math.max(src, dst);

            String demandKey = first + "-" + second;

            if (!processedDemandPairs.add(demandKey)) {
                continue;
            }

            ArrayList<Integer>[] paths = YenKSP.kShortestPaths(
                    fullGraph,
                    src,
                    dst,
                    K
            );

            if (paths == null || paths.length == 0) {
                continue;
            }

            for (ArrayList<Integer> path : paths) {

                if (path == null || path.isEmpty()) {
                    continue;
                }

                for (Integer nodeId : path) {

                    if (nodeId == null) {
                        continue;
                    }

                    // Somente nos EONOXC podem atuar como monitores logicos.
                    if (!(cp.getPT().getNode(nodeId) instanceof EONOXC)) {
                        continue;
                    }

                    // Monitores ja ativos nao sao candidatos adicionais.
                    if (activeMonitors.contains(nodeId)) {
                        continue;
                    }

                    Integer currentUtility = utility.get(nodeId);

                    if (currentUtility == null) {
                        utility.put(nodeId, 1);
                    } else {
                        utility.put(nodeId, currentUtility + 1);
                    }
                }
            }
        }

        return utility;
    }

    /**
     * Seleciona deterministicamente o candidato com maior utilidade.
     *
     * Em caso de empate, escolhe o menor nodeId.
     *
     * Retorna -1 quando nao existe candidato valido.
     */
    private int selectBestMonitorCandidate(
            Map<Integer, Integer> monitorUtility) {

        if (monitorUtility == null || monitorUtility.isEmpty()) {
            return -1;
        }

        int bestMonitorCandidate = -1;
        int bestMonitorUtility = -1;

        for (Map.Entry<Integer, Integer> entry
                : monitorUtility.entrySet()) {

            int nodeId = entry.getKey();
            int utilityValue = entry.getValue();

            if (utilityValue > bestMonitorUtility
                    || (utilityValue == bestMonitorUtility
                    && (bestMonitorCandidate == -1
                    || nodeId < bestMonitorCandidate))) {

                bestMonitorCandidate = nodeId;
                bestMonitorUtility = utilityValue;
            }
        }

        return bestMonitorCandidate;
    }

    /**
     * Seleciona deterministicamente o proximo probe de monitoramento.
     *
     * A selecao utiliza somente: - fullGraph, que representa a topologia
     * conhecida estruturalmente; - conjunto de monitores ativos; - estado de
     * conhecimento dos enlaces; - probes ja executados.
     *
     * O estado fisico pos-falha NAO e consultado durante a selecao.
     *
     * Nesta heuristica, entre os caminhos candidatos nao redundantes, e
     * escolhido aquele que contem a maior quantidade de enlaces UNKNOWN.
     */
    private Probe selectNextProbe(List<Flow> pending, int iteration) {

        if (pending == null || pending.isEmpty()) {
            return null;
        }

        List<Integer> orderedActiveMonitors
                = new ArrayList<>(activeMonitors);

        Collections.sort(orderedActiveMonitors);

        System.out.println(
                "[PROBE-MONITORS] iteration="
                + iteration
                + " | activeMonitors="
                + orderedActiveMonitors
        );

        int monitorPairs = 0;

        for (int i = 0; i < orderedActiveMonitors.size(); i++) {
            for (int j = 0; j < orderedActiveMonitors.size(); j++) {

                if (i == j) {
                    continue;
                }

                monitorPairs++;
            }
        }

        System.out.println(
                "[PROBE-MONITOR-PAIRS] iteration="
                + iteration
                + " | pairs="
                + monitorPairs
        );

        int bestProbeSrc = -1;
        int bestProbeDst = -1;
        int bestProbeUnknownCount = 0;
        int[] bestProbeNodes = null;
        int[] bestProbeLinks = null;

        int monitorPairPaths = 0;

        for (int i = 0; i < orderedActiveMonitors.size(); i++) {

            for (int j = 0; j < orderedActiveMonitors.size(); j++) {

                if (i == j) {
                    continue;
                }

                int srcMonitor = orderedActiveMonitors.get(i);
                int dstMonitor = orderedActiveMonitors.get(j);

                ArrayList<Integer>[] monitorPaths
                        = YenKSP.kShortestPaths(
                                fullGraph,
                                srcMonitor,
                                dstMonitor,
                                1
                        );
                if (monitorPaths != null
                        && monitorPaths.length > 0
                        && monitorPaths[0] != null
                        && !monitorPaths[0].isEmpty()) {

                    monitorPairPaths++;

                    int[] monitorNodes = convertIntegers(monitorPaths[0]);

                    if (monitorNodes.length < 2) {
                        continue;
                    }

                    int monitorUnknownCount = 0;
                    boolean validMonitorPath = true;

                    int[] monitorLinks
                            = new int[monitorNodes.length - 1];

                    for (int k = 0; k < monitorNodes.length - 1; k++) {

                        Link link = cp.getPT().getLink(
                                monitorNodes[k],
                                monitorNodes[k + 1]
                        );

                        if (link == null) {
                            validMonitorPath = false;
                            break;
                        }

                        monitorLinks[k] = link.getID();

                        if (linkStates.get(link.getID()) == ComponentState.UNKNOWN) {
                            monitorUnknownCount++;
                        }
                    }

                    if (validMonitorPath
                            && monitorUnknownCount > 0
                            && !isRedundantProbe(monitorLinks)) {

                        if (monitorUnknownCount > bestProbeUnknownCount) {

                            bestProbeUnknownCount = monitorUnknownCount;
                            bestProbeSrc = srcMonitor;
                            bestProbeDst = dstMonitor;

                            bestProbeNodes = monitorNodes;
                            bestProbeLinks = monitorLinks;
                        }
                        /*
                        System.out.println(
                            "[PROBE-MONITOR-CANDIDATE] iteration="
                            + iteration
                            + " | src="
                            + srcMonitor
                            + " | dst="
                            + dstMonitor80
                            + " | unknownLinks="
                            + monitorUnknownCount
                        );
                         */
                    }
                }
            }
        }

        System.out.println(
                "[PROBE-MONITOR-PATHS] iteration="
                + iteration
                + " | pairsWithPath="
                + monitorPairPaths
        );

        System.out.println(
                "[PROBE-MONITOR-BEST] iteration="
                + iteration
                + " | src="
                + bestProbeSrc
                + " | dst="
                + bestProbeDst
                + " | unknownLinks="
                + bestProbeUnknownCount
        );

        if (bestProbeSrc >= 0
                && bestProbeDst >= 0
                && bestProbeNodes != null
                && bestProbeLinks != null
                && bestProbeUnknownCount > 0) {

            return new Probe(
                    bestProbeSrc,
                    bestProbeDst,
                    bestProbeNodes,
                    bestProbeLinks,
                    iteration
            );
        }
        return null;
    }

    /**
     * Verifica se um caminho de probe ja foi executado anteriormente.
     *
     * Nesta primeira politica de redundancia, dois probes sao considerados
     * redundantes quando percorrem exatamente a mesma sequencia de enlaces.
     */
    private boolean isRedundantProbe(int[] candidateLinks) {

        if (candidateLinks == null || candidateLinks.length == 0) {
            return false;
        }

        for (Probe previousProbe : probes) {

            int[] previousLinks = previousProbe.getPathLinks();

            if (previousLinks == null
                    || previousLinks.length != candidateLinks.length) {
                continue;
            }

            boolean samePath = true;

            for (int i = 0; i < candidateLinks.length; i++) {

                if (previousLinks[i] != candidateLinks[i]) {
                    samePath = false;
                    break;
                }
            }

            if (samePath) {
                return true;
            }
        }

        return false;
    }

    /**
     * Restaura fluxos críticos de forma progressiva.
     *
     * <p>
     * A cada iteração:
     * <ol>
     * <li>pode ativar no máximo um monitor adicional, respeitando Δ;</li>
     * <li>seleciona e executa, quando existir, um novo probe informativo;</li>
     * <li>atualiza observações, Failure Centrality e {@code knownGraph};</li>
     * <li>ordena os fluxos pendentes por score e tenta restaurá-los;</li>
     * <li>remove da lista os fluxos restaurados.</li>
     * </ol>
     *
     * <p>
     * Se não houver restauração mas um probe informativo tiver sido executado,
     * o processo continua. A recuperação termina naturalmente quando nenhum
     * fluxo é restaurado e nenhum novo probe informativo está disponível.
     */
    private void restoreCriticalFlows(WeightedGraph postGraph, List<Flow> criticalFlows) {
        int K = 10;

        // Ordenação inicial simples por maior banda.
        Collections.sort(criticalFlows, (f1, f2)
                -> Integer.compare(f2.getBwReq(), f1.getBwReq())
        );

        List<Flow> pending = new ArrayList<>(criticalFlows);

        /*
         * DIAGNÓSTICO DE VALIDAÇÃO (oracle-free para o algoritmo):
         * verifica a restaurabilidade física/EON no grafo pós-falha sem utilizar
         * o resultado em seleção de monitores, probes ou rotas de recuperação.
         *
         * O diagnóstico é deliberadamente separado do mecanismo decisório.
         */
        System.out.println(
                "[PHYSICAL-RESTORABILITY] Verificando caminhos fisicos pos-falha."
        );

        for (Flow f : criticalFlows) {
            ArrayList<Integer>[] physicalPaths = YenKSP.kShortestPaths(
                    postGraph,
                    f.getSource(),
                    f.getDestination(),
                    1
            );

            boolean physicalPathExists
                    = physicalPaths != null
                    && physicalPaths.length > 0
                    && physicalPaths[0] != null
                    && !physicalPaths[0].isEmpty();

            System.out.println(
                    "[PHYSICAL-RESTORABILITY] flow=" + f.getID()
                    + " | src=" + f.getSource()
                    + " | dst=" + f.getDestination()
                    + " | pathExists=" + physicalPathExists
                    + " | path="
                    + (physicalPathExists ? physicalPaths[0].toString() : "[]")
            );

            if (physicalPathExists) {
                diagnoseEONRestorability(f, postGraph);
            }
        }

        int iteration = 0;

        while (!pending.isEmpty()) {
            iteration++;

            System.out.println(
                    "[ETAPA 06] Iteracao progressiva=" + iteration
                    + " | Pendentes=" + pending.size()
            );

            if (monitorBudgetResidual > 0) {

                Map<Integer, Integer> monitorUtility
                        = computeMonitorUtility(pending);

                int bestMonitorCandidate
                        = selectBestMonitorCandidate(monitorUtility);

                if (bestMonitorCandidate >= 0) {

                    int bestMonitorUtility
                            = monitorUtility.get(bestMonitorCandidate);

                    if (bestMonitorUtility > 0) {

                        boolean monitorActivated
                                = activateAdditionalMonitor(bestMonitorCandidate);

                        System.out.println(
                                "[MONITOR-ACTIVATION] iteration="
                                + iteration
                                + " | node="
                                + bestMonitorCandidate
                                + " | utility="
                                + bestMonitorUtility
                                + " | activated="
                                + monitorActivated
                                + " | additionalMonitors="
                                + additionalMonitors.size()
                                + " | activeMonitors="
                                + activeMonitors.size()
                                + " | residualBudget="
                                + monitorBudgetResidual
                        );
                    }
                }
            }

            /*
             * Seleciona o próximo probe utilizando somente o conhecimento
             * disponível ao algoritmo.
             *
             * Neste ponto, a seleção NÃO consulta o estado físico pós-falha.
             */
            Probe selectedProbe = selectNextProbe(pending, iteration);

            if (selectedProbe != null) {

                System.out.println(
                        "[PROBE-SELECTION] iteration=" + iteration
                        + " | src=" + selectedProbe.getSourceMonitor()
                        + " | dst=" + selectedProbe.getDestinationMonitor()
                        + " | links=" + selectedProbe.getPathLinks().length
                );

                /*
                 * O probe já foi selecionado.
                 * Agora sua execução consulta o estado físico real apenas
                 * para produzir o resultado observado: WORKING ou FAILED.
                 */
                probes.add(selectedProbe);

                ProbeResult selectedResult = executeProbe(selectedProbe);

                /*
                 * Converte o resultado do probe em conhecimento observável
                 * pelo algoritmo.
                 */
                Observation selectedObservation
                        = createObservation(selectedProbe);

                observations.add(selectedObservation);

                System.out.println(
                        "[PROBE-EXECUTION] iteration=" + iteration
                        + " | src=" + selectedProbe.getSourceMonitor()
                        + " | dst=" + selectedProbe.getDestinationMonitor()
                        + " | result=" + selectedResult
                        + " | workingLinks="
                        + selectedObservation.getWorkingLinksConfirmed().length
                        + " | failedPathLinks="
                        + selectedObservation.getFailedPathLinks().length
                );
                calculateFailureCentralityDiagnostics();
                applyDeterministicFailureInferences();
                updateKnownGraphFromComponentStates();

            } else {

                System.out.println(
                        "[PROBE-SELECTION] iteration=" + iteration
                        + " | nenhum probe informativo encontrado"
                );
            }

            boolean recoveredInThisIteration = false;

            // Ordenação dinâmica por score PRoTOn-like.
            pending.sort((f1, f2) -> {
                double score1 = computeScore(f1, knownGraph);
                double score2 = computeScore(f2, knownGraph);
                return Double.compare(score2, score1);
            });

            Iterator<Flow> it = pending.iterator();

            while (it.hasNext()) {
                Flow f = it.next();

                System.out.println(
                        "[ETAPA 06] Tentando restaurar fluxo ID=" + f.getID()
                        + " src=" + f.getSource()
                        + " dst=" + f.getDestination()
                        + " bw=" + f.getBwReq()
                );

                debugNodeDegree(
                        knownGraph,
                        f.getSource(),
                        f.getDestination()
                );

                ArrayList<Integer>[] paths = YenKSP.kShortestPaths(
                        knownGraph,
                        f.getSource(),
                        f.getDestination(),
                        K
                );

                boolean recovered = tryRecovery(f, paths);

                if (recovered) {

                    System.out.println(
                            "[ETAPA 06] Fluxo restaurado ID=" + f.getID()
                    );

                    it.remove();
                    recoveredInThisIteration = true;

                } else {

                    System.out.println(
                            "[ETAPA 06] Fluxo nao restaurado nesta iteracao ID="
                            + f.getID()
                    );
                }
            }

            if (!recoveredInThisIteration) {

                if (selectedProbe != null) {

                    System.out.println(
                            "[ETAPA 06] Nenhuma restauracao, mas um novo probe foi executado. "
                            + "Iniciando nova iteracao de monitoramento."
                    );

                    continue;
                }

                System.out.println(
                        "[ETAPA 06] Nenhum fluxo restaurado, nenhum novo enlace conhecido "
                        + "e nenhum probe informativo disponivel. "
                        + "Encerrando recuperacao progressiva."
                );

                break;
            }
        }

        // Fluxos que permanecerem pendentes são descartados.
        for (Flow f : pending) {

            System.out.println(
                    "[ETAPA 06] Fluxo nao recuperado apos iteracoes -> dropFlow ID="
                    + f.getID()
            );

            cp.dropFlow(f);
            f.updateTransmittedBw();
        }
    }

    private void restoreNonCriticalFlows(WeightedGraph postGraph, List<Flow> nonCriticalFlows) {
        // Futuro: aplicar lógica semelhante aos críticos, mas com menor prioridade.
    }

    /* ============================================================
     * ETAPA 07 - ROTEAMENTO DE FLUXOS NOVOS
     * ============================================================ */
    /**
     * Tenta alocar um fluxo novo usando caminhos candidatos. Usado para
     * chegadas normais, fora do contexto de recuperação de desastre.
     */
    private boolean tryRerouteAndRestore(Flow f, ArrayList<Integer>[] paths) {

        if (paths == null) {
            return false;
        }

        long id;
        LightPath[] lps = new LightPath[1];

        OUTER:
        for (ArrayList<Integer> path : paths) {
            if (path == null || path.isEmpty()) {
                continue;
            }

            int[] nodes = convertIntegers(path);
            if (nodes.length == 0) {
                continue;
            }

            int[] links = new int[nodes.length - 1];
            for (int j = 0; j < nodes.length - 1; j++) {
                links[j] = cp.getPT().getLink(nodes[j], nodes[j + 1]).getID();
            }

            double sizeRoute = 0;
            for (int linkId : links) {
                sizeRoute += cp.getPT().getLink(linkId).getWeight();
            }

            int modulation = Modulation.getBestModulation(sizeRoute);

            // Não tenta converter banda para slots quando nenhuma modulação suporta a rota.
            if (modulation < 0) {
                continue;
            }

            f.setModulation(modulation);

            int requiredSlots = Modulation.convertRateToSlot(
                    f.getBwReq(),
                    EONPhysicalTopology.getSlotSize(),
                    modulation
            );

            if (requiredSlots >= 100000) {
                continue;
            }

            for (int linkId : links) {
                if (!((EONLink) cp.getPT().getLink(linkId)).hasSlotsAvaiable(requiredSlots)) {
                    continue OUTER;
                }
            }

            int[] firstSlot = ((EONLink) cp.getPT().getLink(links[0]))
                    .getSlotsAvailableToArray(requiredSlots);

            for (int slot : firstSlot) {
                EONLightPath lp = cp.createCandidateEONLightPath(
                        f.getSource(),
                        f.getDestination(),
                        links,
                        slot,
                        slot + requiredSlots - 1,
                        modulation
                );

                if ((id = cp.getVT().createLightpath(lp)) >= 0) {
                    lps[0] = cp.getVT().getLightpath(id);

                    if (cp.acceptFlow(f.getID(), lps)) {
                        return true;
                    } else {
                        cp.getVT().deallocatedLightpath(id);
                    }
                }
            }
        }

        return false;
    }

    /* ============================================================
     * ETAPA 08 - RECUPERAÇÃO DE FLUXOS INTERROMPIDOS
     * ============================================================ */
    /**
     * Tenta recuperar um fluxo interrompido.
     *
     * Importante: - Usa acceptFlow em vez de rerouteFlow, pois o fluxo
     * interrompido pode não estar mais em estado interno adequado para reroute
     * no ONS. - Aplica limite de tentativas por caminho. - Utiliza apenas
     * caminhos disponiveis na visao conhecida da rede. - Preserva as restricoes
     * EON de modulacao, slots e lightpaths.
     */
    private boolean tryRecovery(Flow f, ArrayList<Integer>[] paths) {
        System.out.println("[ETAPA 08] Iniciando tentativa de recuperacao do fluxo ID=" + f.getID());

        if (paths == null || paths.length == 0) {
            System.out.println("[ETAPA 08] Nenhum caminho candidato para fluxo ID=" + f.getID());
            return false;
        }

        long id;
        LightPath[] lps = new LightPath[1];

        OUTER:
        for (ArrayList<Integer> path : paths) {

            if (path == null || path.isEmpty()) {
                continue;
            }

            System.out.println(
                    "[ETAPA 08] Caminho candidato para fluxo ID="
                    + f.getID()
                    + ": "
                    + path
            );

            int[] nodes = convertIntegers(path);
            if (nodes.length == 0) {
                continue;
            }

            int[] links = new int[nodes.length - 1];
            for (int j = 0; j < nodes.length - 1; j++) {
                links[j] = cp.getPT().getLink(nodes[j], nodes[j + 1]).getID();
            }

            System.out.print("[ETAPA 08] Links da rota para fluxo ID=" + f.getID() + ": ");
            for (int linkId : links) {
                System.out.print(linkId + " ");
            }
            System.out.println();

            double sizeRoute = 0;
            for (int linkId : links) {
                sizeRoute += cp.getPT().getLink(linkId).getWeight();
            }

            int modulation = Modulation.getBestModulation(sizeRoute);

            // Se nenhuma modulação suportar oficialmente a rota,
            // este caminho é descartado e o algoritmo tenta o próximo candidato.
            if (modulation < 0) {
                System.out.println("[ETAPA 08] Rota descartada: nenhuma modulacao suporta oficialmente o fluxo ID="
                        + f.getID()
                        + " rotaSize=" + sizeRoute);
                continue;
            }

            f.setModulation(modulation);

            int requiredSlots = Modulation.convertRateToSlot(
                    f.getBwReq(),
                    EONPhysicalTopology.getSlotSize(),
                    modulation
            );

            if (requiredSlots >= 100000) {
                System.out.println("[ETAPA 08] Modulacao invalida para fluxo ID=" + f.getID()
                        + " rotaSize=" + sizeRoute
                        + " requiredSlots=" + requiredSlots);
                continue;
            }

            System.out.println("[ETAPA 08] Fluxo ID=" + f.getID()
                    + " rotaSize=" + sizeRoute
                    + " modulation=" + modulation
                    + " requiredSlots=" + requiredSlots);

            for (int linkId : links) {
                if (!((EONLink) cp.getPT().getLink(linkId)).hasSlotsAvaiable(requiredSlots)) {
                    System.out.println("[ETAPA 08] Sem slots no link ID=" + linkId
                            + " para fluxo ID=" + f.getID()
                            + " requiredSlots=" + requiredSlots);
                    continue OUTER;
                }
            }

            int[] firstSlot = ((EONLink) cp.getPT().getLink(links[0]))
                    .getSlotsAvailableToArray(requiredSlots);

            System.out.println("[ETAPA 08] Quantidade de slots candidatos no primeiro link: " + firstSlot.length);

            // Limita a busca por slots para evitar varredura exaustiva do espectro.
            int maxAttempts = 20;
            int attempts = 0;

            for (int slot : firstSlot) {
                if (attempts >= maxAttempts) {
                    System.out.println("[ETAPA 08] Limite de tentativas atingido para fluxo ID=" + f.getID());
                    break;
                }

                attempts++;

                System.out.println("[ETAPA 08] Tentando criar lightpath no slot inicial=" + slot
                        + " slotFinal=" + (slot + requiredSlots - 1));

                EONLightPath lp = cp.createCandidateEONLightPath(
                        f.getSource(),
                        f.getDestination(),
                        links,
                        slot,
                        slot + requiredSlots - 1,
                        modulation
                );

                if ((id = cp.getVT().createLightpath(lp)) >= 0) {
                    lps[0] = cp.getVT().getLightpath(id);

                    System.out.println("[ETAPA 08] Lightpath criado ID=" + id
                            + " para fluxo ID=" + f.getID());

                    // Reprovisiona o fluxo interrompido.
                    if (cp.acceptFlow(f.getID(), lps)) {
                        System.out.println("[ETAPA 08] Fluxo aceito novamente ID=" + f.getID());

                        if (isInterruptedFlow(f)) {
                            cp.restoreFlow(f);
                            System.out.println("[ETAPA 08] Fluxo marcado como restaurado ID=" + f.getID());
                        }

                        return true;
                    } else {
                        System.out.println("[ETAPA 08] acceptFlow recusou fluxo ID=" + f.getID()
                                + ". Desalocando lightpath ID=" + id);
                        cp.getVT().deallocatedLightpath(id);
                    }
                } else {
                    System.out.println("[ETAPA 08] Falha ao criar lightpath para fluxo ID=" + f.getID()
                            + " no slot inicial=" + slot);
                }
            }
        }

        return false;

    }

    /**
     * Diagnóstico experimental de pré-viabilidade EON.
     *
     * <p>
     * Usa até K=10 caminhos do {@code postGraph} apenas para validação offline.
     * Verifica alcance/modulação, quantidade de slots e continuidade espectral,
     * mas NÃO cria lightpath e NÃO altera decisões do algoritmo.
     */
    private void diagnoseEONRestorability(
            Flow f,
            WeightedGraph postGraph) {

        System.out.println(
                "[EON-RESTORABILITY] Iniciando diagnostico para flow="
                + f.getID()
                + " | src=" + f.getSource()
                + " | dst=" + f.getDestination()
        );

        final int K = 10;

        ArrayList<Integer>[] paths
                = YenKSP.kShortestPaths(
                        postGraph,
                        f.getSource(),
                        f.getDestination(),
                        K
                );

        if (paths == null || paths.length == 0) {
            System.out.println(
                    "[EON-RESTORABILITY] flow="
                    + f.getID()
                    + " | physicalPath=false"
            );
            return;
        }

        boolean preAllocationFeasible = false;

        int pathIndex = 0;

        for (ArrayList<Integer> path : paths) {

            pathIndex++;

            if (path == null || path.isEmpty()) {
                continue;
            }

            int[] nodes = convertIntegers(path);

            if (nodes.length < 2) {
                continue;
            }

            int[] links = new int[nodes.length - 1];

            for (int j = 0; j < nodes.length - 1; j++) {
                links[j]
                        = cp.getPT()
                                .getLink(nodes[j], nodes[j + 1])
                                .getID();
            }

            double sizeRoute = 0;

            for (int linkId : links) {
                sizeRoute
                        += cp.getPT()
                                .getLink(linkId)
                                .getWeight();
            }

            int modulation
                    = Modulation.getBestModulation(sizeRoute);

            if (modulation < 0) {

                System.out.println(
                        "[EON-RESTORABILITY] flow="
                        + f.getID()
                        + " | pathIndex=" + pathIndex
                        + " | modulationSupported=false"
                        + " | routeSize=" + sizeRoute
                );

                continue;
            }

            int requiredSlots
                    = Modulation.convertRateToSlot(
                            f.getBwReq(),
                            EONPhysicalTopology.getSlotSize(),
                            modulation
                    );

            if (requiredSlots >= 100000) {

                System.out.println(
                        "[EON-RESTORABILITY] flow="
                        + f.getID()
                        + " | pathIndex=" + pathIndex
                        + " | invalidRequiredSlots="
                        + requiredSlots
                );

                continue;
            }

            boolean eachLinkHasCapacity = true;

            for (int linkId : links) {

                EONLink link
                        = (EONLink) cp.getPT().getLink(linkId);

                if (!link.hasSlotsAvaiable(requiredSlots)) {

                    eachLinkHasCapacity = false;

                    System.out.println(
                            "[EON-RESTORABILITY] flow="
                            + f.getID()
                            + " | pathIndex=" + pathIndex
                            + " | link=" + linkId
                            + " | hasRequiredSlots=false"
                    );

                    break;
                }
            }

            if (!eachLinkHasCapacity) {
                continue;
            }

            /*
             * Calcula os slots iniciais que aparecem como disponíveis
             * em TODOS os enlaces do caminho.
             *
             * Isso testa continuidade espectral sem criar lightpath.
             */
            Set<Integer> commonSlots = null;

            for (int linkId : links) {

                int[] availableSlots
                        = ((EONLink) cp.getPT().getLink(linkId))
                                .getSlotsAvailableToArray(requiredSlots);

                Set<Integer> linkSlots = new HashSet<>();

                for (int slot : availableSlots) {
                    linkSlots.add(slot);
                }

                if (commonSlots == null) {
                    commonSlots = new HashSet<>(linkSlots);
                } else {
                    commonSlots.retainAll(linkSlots);
                }

                if (commonSlots.isEmpty()) {
                    break;
                }
            }

            int commonSlotCount
                    = commonSlots == null
                            ? 0
                            : commonSlots.size();

            System.out.println(
                    "[EON-RESTORABILITY] flow="
                    + f.getID()
                    + " | pathIndex=" + pathIndex
                    + " | path=" + path
                    + " | routeSize=" + sizeRoute
                    + " | modulation=" + modulation
                    + " | requiredSlots=" + requiredSlots
                    + " | commonSlotStarts="
                    + commonSlotCount
            );

            if (commonSlotCount > 0) {

                preAllocationFeasible = true;

                System.out.println(
                        "[EON-RESTORABILITY] flow="
                        + f.getID()
                        + " | RESULT=PREALLOCATION_FEASIBLE"
                        + " | pathIndex=" + pathIndex
                );

                break;
            }
        }

        if (!preAllocationFeasible) {

            System.out.println(
                    "[EON-RESTORABILITY] flow="
                    + f.getID()
                    + " | RESULT=NO_PREALLOCATION_FEASIBLE_PATH"
            );
        }
    }

    /* ============================================================
     * ETAPA 10 - MÉTODOS AUXILIARES
     * ============================================================ */
    private int[] convertIntegers(ArrayList<Integer> integers) {
        int[] ret = new int[integers.size()];
        for (int i = 0; i < ret.length; i++) {
            ret[i] = integers.get(i);
        }
        return ret;
    }

    /**
     * Mostra o grau de origem e destino no grafo conhecido. Ajuda a
     * diagnosticar se o fluxo está sem caminho por isolamento de nó.
     */
    private void debugNodeDegree(WeightedGraph g, int src, int dst) {
        System.out.println("[ETAPA 10] Executando diagnostico de conectividade no knownGraph.");

        int srcDegree = 0;
        int dstDegree = 0;

        for (int i = 0; i < g.size(); i++) {
            if (g.isEdge(src, i)) {
                srcDegree++;
            }
            if (g.isEdge(dst, i)) {
                dstDegree++;
            }
        }

        System.out.println("[ETAPA 10] Grau no knownGraph: src=" + src
                + " degree=" + srcDegree
                + " | dst=" + dst
                + " degree=" + dstDegree);
    }

    private boolean isInterruptedFlow(Flow f) {
        for (Flow interrupted : cp.getInteruptedFlows()) {
            if (interrupted.getID() == f.getID()) {
                return true;
            }
        }
        return false;
    }
}
