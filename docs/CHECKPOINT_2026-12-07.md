\# CHECKPOINT — PRoTOn\_ONS\_FC



\## 1. Identificação



\- Data: 07/12/2026

\- Branch: `feature/failure-centrality`

\- Commit de referência do código: `27ad077`

\- Baseline preservada: `proton-ons-testes-final-v1`

\- Fase atual: 11 — Validação funcional e preparação experimental.

\- Motivo da pausa: elaboração de artigo científico com os resultados e contribuições disponíveis até o momento.



Este checkpoint representa um estado intermediário de desenvolvimento, não uma versão experimental definitiva.



\## 2. Etapas concluídas



\- \[x] Fase 00 — Preservação da implementação baseline.

\- \[x] Fase 01 — Criação da branch Failure Centrality.

\- \[x] Fase 02 — Mapeamento da implementação PRoTOn\_ONS.

\- \[x] Fase 03 — Implementação do modelo de monitoramento.

\- \[x] Fase 04 — Implementação de Probe e Observation.

\- \[x] Fase 05 — Implementação da Failure Centrality.

\- \[x] Fase 06 — Validação conceitual da Failure Centrality.

\- \[x] Fase 07 — Substituição dos mecanismos probabilísticos artificiais.

\- \[x] Fase 08 — Implementação da seleção de probes.

\- \[x] Fase 09 — Implementação do Monitor Placement.

\- \[x] Fase 10 — Integração do ciclo completo de recuperação.



\## 3. Estado da Fase 11



\- \[x] Validação funcional no cenário D1.

\- \[x] Validação funcional no cenário D2.

\- \[x] Identificação e correção do problema de direcionamento dos pares de monitores.

\- \[x] Consolidação dos parâmetros dos cenários D1, D2 e D3.

\- \[x] Remoção dos logs individuais PROBE-MONITOR-CANDIDATE.

\- \[x] Implementação do resumo FC-SUMMARY.

\- \[x] Remoção dos logs de caminhos candidatos vazios.

\- \[x] Auditoria das alterações locais após retomada em dezembro.

\- \[x] Commit das alterações realizadas até o checkpoint.

\- \[ ] Otimização dos logs de tentativas de alocação espectral.

\- \[ ] Compilação e validação controlada da versão consolidada.

\- \[ ] Validação funcional do cenário D3.

\- \[ ] Validação experimental dos orçamentos adicionais de monitores.

\- \[ ] Consolidação das métricas experimentais.

\- \[ ] Congelamento da versão experimental PRoTOn\_ONS\_FC.

\- \[ ] Preparação do pacote experimental para João.



\## 4. Ponto exato de retomada



Arquivo: `src/ra/PRoTOn\_ONS.java`



Método: `tryRecovery()`



Trecho:



```java

for (int slot : firstSlot) {

```



A próxima atividade consiste em analisar e reduzir os logs individuais das tentativas de criação de lightpaths, sem modificar as decisões do algoritmo.



Preservar obrigatoriamente:



\- Limite de 20 tentativas de alocação espectral por caminho.

\- Ordem de avaliação dos slots.

\- Seleção das rotas candidatas.

\- Restrições de modulação.

\- Continuidade e contiguidade espectral.

\- Criação de lightpaths.

\- Mecanismos acceptFlow e restoreFlow.

\- Separação entre conhecimento adquirido e realidade física da rede.



Após a alteração, realizar Clean and Build e executar validação funcional controlada.



\## 5. Decisões metodológicas consolidadas



\### Arquitetura



A implementação adapta mecanismos selecionados do PRoTOn/Net-MARS ao ONS, preservando as características das redes ópticas elásticas.



Não se trata de uma reprodução integral do PRoTOn original nem da implementação completa da tomografia bayesiana.



\### Conhecimento da rede



\- fullGraph: topologia nominal.

\- postFailureGraph: realidade física após o desastre.

\- knownGraph: conhecimento confirmado pelo monitoramento.

\- linkStates: estados UNKNOWN, KNOWN\_WORKING e KNOWN\_FAILED.



O postFailureGraph não pode ser utilizado como fonte privilegiada de conhecimento para decisões de recuperação ou seleção de probes.



Sua utilização é permitida na execução física dos probes e nos diagnósticos experimentais independentes.



\### Failure Centrality



Preservar os cálculos de T1, Rv, T2 e FC.



Somente a inferência determinística T1 igual a 1 confirma um enlace como KNOWN\_FAILED.



A componente probabilística intermediária permanece diagnóstica na implementação atual.



\### Monitoramento



\- Monitores iniciais: origens e destinos das demandas afetadas.

\- Orçamento adicional experimental: Delta = 0, 5 e 10.

\- Pares de monitores direcionados.

\- Uma sondagem selecionada por iteração do ciclo progressivo.

\- Encerramento natural quando não houver possibilidade de progresso.

\- Não confirmar automaticamente o enlace reverso de uma sondagem bem-sucedida.



\### Cenários de desastre



Topologia Minnesota:



\- 681 nós.

\- 921 enlaces físicos.

\- 1842 enlaces direcionados.

\- Fator de conversão de distância: alpha = 3.0.



| Cenário | Raio | Enlaces físicos afetados | Prior |

|---|---:|---:|---:|

| D1 | 180 | 19 | 0.02062975027144408 |

| D2 | 274 | 46 | 0.0499457111834962 |

| D3 | 360 | 93 | 0.10097719869706841 |



O prior representa a severidade global previamente configurada do cenário, sem revelar a identidade dos enlaces afetados.



\## 6. Validações funcionais realizadas



Resultados registrados durante o desenvolvimento, com carga 50 e orçamento adicional de 10 monitores:



| Cenário | Seed | Interrompidas | Restauradas |

|---|---:|---:|---:|

| D1 | 1 | 4 | 0 |

| D1 | 13 | 2 | 1 |

| D1 | 17 | 4 | 1 |

| D2 antes da correção direcional | 1 | 12 | 0 |

| D2 após a correção direcional | 1 | 12 | 2 |



No cenário D2, os fluxos 1632 e 1652 foram restaurados após a correção dos pares direcionados de monitores.



Esses resultados demonstram a viabilidade funcional da arquitetura, mas não comprovam superioridade ou equivalência de desempenho em relação à baseline.



Os resultados brutos devem ser recuperados e verificados antes de sua utilização em publicações científicas.



\## 7. Limitação a registrar na dissertação



O mecanismo de recuperação não realiza busca espectral exaustiva.



Para cada rota candidata, são avaliadas no máximo 20 posições de slot obtidas a partir do primeiro enlace da rota.



Essa restrição foi mantida da implementação baseline para preservar a comparabilidade experimental entre as variantes avaliadas.



Não modificar essa característica durante a otimização dos logs.



\## 8. Planejamento experimental



\### Fase A



\- Cenários D1, D2 e D3.

\- Carga 50.

\- Seeds 1 a 30.

\- Delta = 0, 5 e 10.

\- Total planejado: 270 simulações FC.



\### Fase B



\- Cenários D1, D2 e D3.

\- Cargas de 10 a 100, com incremento de 10.

\- Seeds 1 a 50.

\- Delta = 0, 5 e 10.

\- Total planejado: 4500 simulações FC.



A matriz experimental deverá ser confirmada antes do congelamento definitivo da versão.



\## 9. Roadmap restante



\- \[ ] Fase 11 — Concluir validação funcional e preparação experimental.

\- \[ ] Fase 12 — Sanity tests controlados.

\- \[ ] Fase 13 — Campanha experimental Fase A.

\- \[ ] Fase 14 — Análise comparativa com a baseline.

\- \[ ] Fase 15 — Campanha experimental Fase B.

\- \[ ] Fase 16 — Congelamento da versão FC e pacote experimental.

\- \[ ] Fase 17 — Implementação do MCFP em nova branch.



O congelamento da versão e a preparação do pacote experimental deverão ocorrer antes da execução da campanha oficial por João.



O desenvolvimento do MCFP poderá ocorrer paralelamente à campanha FC, após seu congelamento.



\## 10. Regras de versionamento



\- Preservar a branch main e as tags históricas.

\- Não utilizar git add .

\- Não incluir resultados gerados em Chart/testes nos commits de código.

\- Realizar uma alteração por vez, seguida de validação.

\- Registrar decisões metodológicas na documentação existente.

\- Não iniciar o MCFP antes do congelamento da versão FC.



\## 11. Retomada após elaboração do artigo



1\. Consultar este documento.

2\. Confirmar a branch e a tag do checkpoint.

3\. Executar git status.

4\. Verificar eventuais alterações locais.

5\. Retomar a Fase 11 no método tryRecovery().

6\. Continuar o roadmap sem repetir etapas já concluídas.



A elaboração do artigo constitui uma frente acadêmica temporária e independente. O escopo do artigo não deve alterar inadvertidamente a metodologia ou a implementação preservada neste checkpoint.



\## 12. Documentação complementar



\- DESIGN\_DECISIONS.md

\- EXPERIMENT\_NOTES.md

\- FAILURE\_CENTRALITY\_ROADMAP

