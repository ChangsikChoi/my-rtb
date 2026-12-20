# 성능 검증

> 2026년 10월에 측정한 기록입니다. 당시에는 0 이하 예약액을 거절하는 검증과 캠페인 상세 캐시가 없었습니다. 이후 캠페인 100개 조건에서 별도로 측정한 결과는 [정상 부하 비교](perf/results/CAMPAIGN-CACHE-100.md) · [포화 부하 비교](perf/results/CAMPAIGN-CACHE.md)에서 확인할 수 있습니다.

개인 RTB 프로젝트의 `bidder`를 대상으로 Redis 예산 예약의 정합성, 캠페인 수에 따른 입찰 처리 한계, 긴 부하에서의 만료 환불을 측정했습니다. 이 수치는 Apple M4 MacBook Air의 로컬 Docker Compose 기준입니다.

## 요약

| 실험 | 확인한 결과 |
| --- | --- |
| 예산 정합성 | 캠페인 1개, 20초 부하, 3개 조건을 3회씩 검증했습니다. 성공 입찰 75,300건이 각 회차의 예산 용량과 일치했고, 최종 잔액과 예약 키 판정은 9/9 통과했습니다. 목표 2,000 req/s에서 실제 완료율은 약 1,025~1,606 req/s, 드롭은 7,856~18,571건/회였습니다. |
| 60초 처리 기준선 | 캠페인 10 / 100 / 1,000개에서 **750 / 200 / 18 req/s**가 60초 단계 3회 모두 p99 ≤ 100ms, 드롭 < 1%, 입찰 오류 0을 충족했습니다. |
| 캠페인 조회 비용 | 요청당 `HGETALL`은 10 / 100 / 1,000회였습니다. 큰 캠페인 조건에서 Lettuce 스레드 한 개의 CPU 사용량이 두드러졌습니다. |
| 10분 지속 부하 | 캠페인 10개에서 700 req/s는 지연 기준을 충족했으나 미환불 예약 추정치가 98,857건에 도달했습니다. 750 req/s는 첫 1분 지연 기준을 초과했습니다. |

## 검증 환경과 방법

| 항목 | 조건 |
| --- | --- |
| 호스트 | Apple M4 MacBook Air 10코어. k6와 Docker가 같은 호스트에서 실행됩니다. 입찰 기준선·지속 부하는 저전력 모드, 예산 정합성은 일반 모드입니다. |
| 서비스와 자원 | 단일 bidder(2 vCPU / 1 GiB, 힙 512 MiB 고정, G1)와 단일 Redis(1 vCPU / 512 MiB). 관리 서비스·PostgreSQL·Kafka·Schema Registry·로그 소비자도 함께 실행했습니다. [리소스 설정](perf/docker-compose.perf.yml) |
| 부하 모델 | k6 `constant-arrival-rate`로 목표 iteration 시작률을 고정합니다. 사용 가능한 VU가 없어 시작하지 못한 iteration을 `dropped_iterations`로 기록합니다. |
| 60초 단계 | 각 캠페인 수에서 요청률을 단계적으로 올려 60초씩 측정하고 같은 조건을 3회 반복했습니다. p99 ≤ 100ms, 드롭 < 1%, 입찰 오류 0을 기준으로 판정했습니다. 활성 캠페인 전부가 적합한 시드이며 부하 중 예산이 소진되지 않게 설정했습니다. win은 호출하지 않습니다. |
| 10분 참고 실험 | 캠페인 10개에서 워밍업 후 60초 k6를 10회 연속 실행했습니다. 같은 스택을 유지했고 요청률당 1회 측정했습니다. |
| 공통 설정 | 트레이싱 샘플링 100%, Kafka 메시지마다 INFO 로그를 남기는 설정을 포함했습니다. 회차별 `env.json`에 전원 모드, 자원, 테스트 파라미터, 실행 이미지 ID를 기록했습니다. |

일반 모드에서 발열에 따라 회차 결과가 흔들려 처리 기준선에 저전력 모드를 사용했습니다. 시작 전 발열·단일 스레드 속도를 확인하고 회차 사이에 쉬었습니다. 저장된 실험들은 동일한 bidder 이미지 ID(`1b28317cdf00…`)로 실행됐습니다. `env.json`의 Git HEAD와 bidder tree는 측정 시점의 소스 정보이며, 실행 이미지가 어떤 소스로 빌드됐는지의 독립 증명은 아닙니다. [상세 환경과 발열 기록](perf/results/BASELINE-pc2.md#측정-조건) · [기준선 환경 예](perf/results/baseline-pc2-c1000-run1/env.json) · [예산 환경 예](perf/results/oversell-pc2-r2000-b20000-run1/env.json)

## 1. 예산 정합성

Redis Lua가 한 번의 실행에서 가용 잔액을 검사하고, 같은 Redis의 가용·예약 예산과 예약 키를 갱신합니다. 이 경계를 확인하기 위해 캠페인 1개에 회당 1원으로 예약할 수 있는 예산을 넣고, 예약 TTL 30초보다 짧은 20초간 부하를 넣었습니다. 성공 입찰의 약 절반은 즉시 win을 호출하고 나머지는 만료 반환을 기다렸습니다. [예약 Lua](bidder/src/main/resources/lua/reserve_budget.lua) · [부하 스크립트](perf/k6/oversell.js) · [잔액 검사](perf/scripts/verify_budget.sh)

| 목표 부하 / 회당 예산 용량 | 완료 bid (3회 합계) | 성공 입찰 (합계) | 확정 (합계) | 만료 반환 추정 (합계) | 실제 완료 bid/s (회차 범위) | dropped iterations (회차 범위) | 판정 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| 500 req/s / 100건 | 30,002 | 300 | 149 | 151 | 499.97~500.01 | 0 | 3/3 |
| 500 req/s / 5,000건 | 30,002 | 15,000 | 7,473 | 7,527 | 499.95~500.01 | 0 | 3/3 |
| 2,000 req/s / 20,000건 | 80,629 | 60,000 | 29,916 | 30,084 | 1,024.58~1,606.36 | 7,856~18,571 | 3/3 |

완료 bid에는 성공 입찰(200)과 미입찰(204)이 포함됩니다. 표의 실제 완료율은 완료 bid를 k6 원본의 총 실행 시간(`testRunDurationMs`)으로 나눈 값입니다. win은 별도 HTTP 호출이며 이 분자에서 제외했습니다. 목표 2,000 req/s 조건에서 예정된 약 4만 iteration 중 약 20~46%가 회차별로 드롭됐습니다. 전체 HTTP 지연 p50은 약 1.28~1.67초였으며, 이 통계에는 bid와 win이 함께 들어 있습니다. [회차별 결과](perf/results/RESULTS.md#예산-정합성) · [고부하 원본 요약 예](perf/results/oversell-pc2-r2000-b20000-run1/oversell-summary.json)

**확인한 결과.** 9회 모두 성공 입찰 수가 설정한 용량과 같았고, `최종 잔액 = 초기 예산 − win 호출 수 × 예약액`, `budget_reserved = 0`, 예약·backup 키 0개를 확인했습니다. 확정 수는 최종 잔액에서 계산했고, 반환 추정은 성공 입찰 수에서 확정 수를 뺀 값입니다. win의 HTTP 204는 확정 성공과 실패에서 동일하므로 정합성 판정은 Redis 값에 의존합니다. `bidding_log`와 `win_log`의 캠페인별 행 수가 각각 성공 입찰·확정 수와 일치한 것은 별도 참고 결과입니다. [Redis·DB 검증 예](perf/results/oversell-pc2-r2000-b20000-run1/verify-result.json) · [WinController](bidder/src/main/java/com/example/bidder/adapter/in/web/win/WinController.java#L20-L25)

**검증 범위.** 단일 bidder·Redis·캠페인에서 관측된 정상 수명주기와 종료 상태입니다. 스크립트의 원자성은 Redis 연산 사이의 경쟁을 줄이는 범위이며, Redis 외부 쓰기나 스크립트 오류 시 앞선 명령의 롤백까지 보장하지 않습니다. 지연·중복·역순 이벤트를 강제하거나 재기동·알림 유실을 주입하는 시험은 별도로 필요합니다.

## 2. 처리 용량과 병목

각 요청률을 60초씩 유지하고 3회 모두 기준을 충족한 단계 중 가장 높은 요청률을 기준선으로 잡았습니다. “완료 bid/s”는 완료 입찰 응답 수를 예정된 단계 시간 60초로 나눈 지표입니다. 포화 단계는 응답 마무리 시간이 붙으므로 전체 실행 시간으로 나눈 처리율과 차이가 있습니다. [단계 스크립트](perf/scripts/run_latency.sh) · [k6 지표 정의](perf/k6/latency.js#L81-L109)

| 활성 캠페인 | 3/3 통과 최대 목표 | 완료 bid/s (회차 범위) | p50 / p95 / p99 중앙값 (ms) | p99 회차 범위 (ms) | 드롭·오류 | 다음 단계 |
| ---: | ---: | ---: | ---: | ---: | --- | --- |
| 10 | **750 req/s** | 750.00~750.02 | 1.30 / 5.44 / 35.49 | 32.01~38.93 | 0 | 875: 2/3, 1,000: 0/3 |
| 100 | **200 req/s** | 200.00~200.02 | 5.41 / 18.11 / 75.77 | 17.50~88.91 | 0 | 225: 0/3 |
| 1,000 | **18 req/s** | 18.00~18.02 | 49.99 / 54.56 / 56.02 | 55.48~74.00 | 0 | 21: 0/3 |

[전체 요청률 표](perf/results/RESULTS.md#처리-용량과-병목)

### 확인한 사실 · Redis 명령과 스레드 CPU

```mermaid
sequenceDiagram
    participant X as k6
    participant B as bidder
    participant R as Redis
    X->>B: POST /dsp/bid
    B->>R: SMEMBERS 활성 캠페인 목록
    B->>R: 활성 캠페인별 HGETALL (N개 명령)
    Note over B: 응답 매핑, 타겟 필터링, CPM 정렬
    B->>R: EVALSHA 예산 예약
    B->>R: HMSET 추적 정보
    B->>R: EXPIRE 추적 정보
    B-->>X: 200 입찰 응답
    R--)B: 예약 키 삭제 후 만료 알림
    B->>R: EVALSHA 반환 Lua
```

- **Redis 명령 수.** 캠페인 수 10 / 100 / 1,000개에서 입찰마다 `HGETALL`은 정확히 10 / 100 / 1,000회였습니다. 반환을 포함한 전체 Redis 명령은 통과 단계에서 입찰당 약 23 / 114 / 1,014회였습니다. `flatMap`은 여러 Hash 조회를 진행할 수 있으므로 N은 **조회 명령 수**입니다. [캐시 적용 전 조회 코드](https://github.com/ChangsikChoi/my-rtb/blob/0f3330f4ad54c102444c2319a1b3ddfb42a8699a/bidder/src/main/java/com/example/bidder/adapter/out/redis/CampaignAdapter.java#L23-L36) · [1,000개·18 req/s 명령 통계](perf/results/baseline-pc2-c1000-run1/step-r18/redis-commandstats.txt)
- **스레드 CPU.** 100개·175 req/s에서는 가장 바쁜 Lettuce 스레드가 약 0.79코어(수집된 bidder 스레드 CPU 합계의 약 89%), Redis 서버가 0.19코어였습니다. 1,000개·18 req/s에서는 각각 약 0.84코어(약 94%)와 0.31코어였습니다. 스레드 합계는 시작·종료 스냅샷 모두에 존재하는 스레드의 합입니다. [100개 스레드 표](perf/results/baseline-pc2-c100-run1/step-r175/bidder-thread-cpu.tsv) · [1,000개 스레드 표](perf/results/baseline-pc2-c1000-run1/step-r18/bidder-thread-cpu.tsv)

### 원인에 대한 해석

큰 캠페인 조건에서는 전수 조회의 응답 처리와 Lettuce I/O 스레드의 CPU 집중이 주요 병목으로 보입니다. 조회 체인에 매핑을 별도 실행기로 보내는 `publishOn`이 없으며, 응답 해석·수집·도메인 변환과 정렬이 이 경로에 이어집니다. 요청당 Lettuce CPU 약 4.5 / 47ms를 단일 코어에 대입하면 약 220 / 21 req/s로, 관측 기준선 200 / 18 req/s에 가깝습니다. 이 계산은 실측을 해석하는 근거이며, 개별 작업의 CPU 비중을 분리하거나 캐시·스레드 변경의 개선 효과를 측정한 값은 아닙니다. [상세 기준선](perf/results/BASELINE-pc2.md#해석)

캠페인 10개에서는 1,000 req/s에서 드롭 없이 처리했지만 p99는 124~198ms였고 bidder CPU는 약 1.69코어였습니다. 조회 외에 HTTP 처리·Kafka 발행·로깅·만료 환불이 병목 후보입니다. 각각의 비용은 분리 측정하지 않았습니다. [10개 측정표](perf/results/baseline-pc2-c10-run1/summary.tsv)

## 3. 한계를 넘었을 때

| 캠페인 수 | 목표 | 완료 bid/s (예정 시간 기준) | p50 | 회차별 드롭 |
| ---: | ---: | ---: | ---: | ---: |
| 100 | 225 req/s | 166.22~168.07 | 6.26~6.33초 | 3,417~3,528 |
| 1,000 | 21 req/s | 17.88~18.53 | 5.58~7.52초 | 149~187 |

두 조건 모두 완료율이 목표에 못 미치고 대기 시간이 수 초로 늘었습니다. 입찰 처리 흐름에 애플리케이션 요청 마감이나 부하 차단이 없으며, 이 실험은 실제 거래소의 취소·타임아웃 뒤 서버가 소비하는 자원까지 측정하지 않았습니다. [100개 포화 단계](perf/results/baseline-pc2-c100-run1/step-r225/step-summary.json) · [1,000개 포화 단계](perf/results/baseline-pc2-c1000-run1/step-r21/step-summary.json)

## 4. 지속 부하에서 드러난 환불 경로 문제

단계 측정에서 만료 환불은 뒤 단계까지 이어질 수 있습니다. 동일한 스택에서 캠페인 10개와 win 호출 0을 유지한 뒤 워밍업 후 60초 k6를 10회 연속 실행했습니다. 미환불 예약 추정치는 캠페인의 `budget_reserved` 합계를 건당 예약액으로 나눈 값입니다. 30초 이내의 정상 예약과 처리가 밀린 예약이 모두 포함됩니다. [수집 방식](perf/scripts/run_sustained.sh#L65-L71)

| 목표 요청률 | 최악 p99 (ms) | 1분 → 10분 미환불 예약 추정치 | TTL 30초 단순 기대값 | 지연 등 기준 |
| ---: | ---: | ---: | ---: | --- |
| 400 req/s | 3.44 | 21,807 → 52,856 | 약 12,000 | 통과 |
| 450 req/s | 5.08 | 24,101 → 61,982 | 약 13,500 | 통과 |
| 500 req/s | 5.04 | 27,034 → 67,183 | 약 15,000 | 통과 |
| 550 req/s | 20.10 | 30,223 → 76,691 | 약 16,500 | 통과 |
| 600 req/s | 28.59 | 33,605 → 84,626 | 약 18,000 | 통과 |
| 650 req/s | 59.82 | 36,547 → 91,847 | 약 19,500 | 통과 |
| 700 req/s | 42.25 | 39,478 → 98,857 | 약 21,000 | 통과 |
| 750 req/s | 232.42 (첫 분) | 41,949 → 107,835 | 약 22,500 | 실패 |

**관측.** 모든 조건에서 드롭·입찰 오류가 0이었지만 미환불 잔액이 증가했습니다. 750 req/s의 2~10분 중 가장 높은 p99는 79.70ms였습니다. 워밍업 150 req/s에서 목표로 즉시 올리는 절차는 첫 분 지연에 영향을 주었을 가능성이 있습니다. 별도 일반 모드의 1,000 req/s 목표·20분 실험에서는 부하 중단 10분 후에도 환불이 기록됐습니다. 그 회차의 로그 집계에서 관측한 만료 리스너 스레드 번호 최댓값은 959,706입니다. 이는 생성 규모의 단서이며 동시 스레드 수를 세는 지표는 아닙니다. [700 req/s 분별 기록](perf/results/sustained-pc2-c10-r700-run1/sustained-summary.tsv) · [750 req/s 분별 기록](perf/results/sustained-pc2-c10-r750-run1/sustained-summary.tsv) · [20분 실험 집계](perf/results/archive-pc2-attempt2/thermal-pc2-c10-r1000/refund-listener-per-minute.tsv)

**해석과 실패 경계.** 키를 실제로 삭제하는 시점, Pub/Sub 통지, 리스너의 스레드 실행과 동기 Lua 호출 사이에 지연이 생길 수 있습니다. 장수명 추적 키 누적이 Redis의 만료 감지에 영향을 주었을 가능성은 있으나, 각 단계의 대기 비용은 분리 측정하지 않았습니다. 구독이 끊기면 알림을 잃을 수 있고, 현재 구현에는 이를 보정할 주기 작업이 없습니다. 그동안 해당 예산은 다음 입찰에 쓸 수 없습니다. [만료 리스너](bidder/src/main/java/com/example/bidder/config/RedisKeyExpirationConfig.java) · [환불 핸들러](bidder/src/main/java/com/example/bidder/adapter/out/redis/RedisExpiredKeyHandler.java)

## 5. 발견한 문제와 개선 계획

캠페인 상세 조회에 인스턴스별 Caffeine 캐시를 적용했습니다. 이 문서의 단계별 기준선과 후속 실험은 기준 코드와 부하 순서가 달라 개선율은 후속 실험의 전후 회차끼리 계산했습니다. 캐시 실험의 공개 자료는 보고서와 집계 TSV이며 원본 ZIP은 로컬에 보관합니다.

| 관찰·근거 | 적용 결과 또는 검토 방향 | 평가 지표 |
| --- | --- | --- |
| 전수 Hash 조회와 Lettuce CPU 집중 | 상세 정보만 5초간 캐싱, 활성 ID와 가용 예산은 Redis에서 확인 | [정상 부하 비교](perf/results/CAMPAIGN-CACHE-100.md) · [포화 부하 비교](perf/results/CAMPAIGN-CACHE.md) |
| 한계 초과 시 지연·드롭과 완료율 저하 | 요청 마감, 과부하 차단, 대기열 제한 검토 | 과부하 유지·회복 중 p99, 완료율 |
| 지속 부하에서 미환불 예약 증가, 만료 리스너 스레드 생성 | 제한된 실행기, 만료 시각 기반 환불 작업과 재처리 검토 | 미환불 예약 추이, 스레드와 CPU, 재시작·알림 유실 시 정합성 |

[개선 작업 메모](perf/NEXT_STEPS.md#4-개선-작업-계획)

## 6. 측정의 한계

- 로컬 단일 호스트·단일 bidder·단일 Redis에서 측정했습니다. 수평 확장, Redis Cluster, 장애 조치, 운영 트래픽은 별도 검증이 필요합니다.
- 60초 기준선과 10분 참고 실험은 모든 캠페인이 적합한 시드의 입찰 경로이며 win은 호출하지 않았습니다. 임의의 타겟 분포나 낙찰·노출·클릭 처리 용량을 대표하지 않습니다.
- 10분 실험은 요청률별 1회, 워밍업 후 목표를 한 번에 올렸습니다. 60초 결과를 장시간 처리 보장으로 해석할 수 없습니다.
- 예산 시나리오는 회차별 성공 수와 종료 상태를 판정합니다. Kafka 저장 건수는 참고이며 이벤트별 대사, 유실·중복, 장애 후 재처리를 입증하지 않습니다.

## 7. 재현 방법

아래 명령은 현재 이미지로 기존 시나리오를 실행합니다. 캐시 전후 비교의 실행 조건은 [정상 부하 비교](perf/results/CAMPAIGN-CACHE-100.md) · [포화 부하 비교](perf/results/CAMPAIGN-CACHE.md)에 따로 기록했습니다.

**데이터 삭제 주의.** 부하 실행 스크립트는 회차 시작에 `docker compose down -v --remove-orphans`를 호출합니다. 같은 Compose 프로젝트의 PostgreSQL·Kafka 볼륨이 삭제됩니다. 아래 예시의 `COMPOSE_PROJECT_NAME`은 보존할 데이터가 없는 별도 프로젝트 이름으로 정합니다. 스크립트가 사용하는 호스트 포트를 점유한 다른 서비스도 확인합니다. [초기화 코드](perf/scripts/lib.sh#L7-L38)

리포지토리 루트에서 Docker(Compose v2), k6, jq, curl, perl, git을 준비합니다. 아래 예제는 측정용 이미지를 미리 빌드했다고 가정합니다. 처음 빌드가 필요하면 첫 측정 명령에 `BUILD=1`을 붙입니다.

```bash
export COMPOSE_PROJECT_NAME=my-rtb-perf

# 예산 정합성 (500 req/s, 회당 5,000건 용량, 3회)
REPEAT=3 RATE=500 BUDGET=5000 perf/scripts/run_oversell.sh repro-oversell-r500-b5000

# 처리 기준선 (활성 캠페인 100개, 60초 단계 3회)
# macOS에서 비교할 전원 모드로 준비한 후 시작 상태를 기록합니다.
perf/scripts/host_gate.sh init
perf/scripts/run_latency_cooled.sh repro-c100 100 50 "100 125 150 175 200 225"

# 생성된 회차 요약을 Markdown으로 모읍니다.
perf/scripts/summarize.sh -o perf/results/REPRO.md repro-
```

기존 결과와 다른 실행 이름을 사용합니다. [측정 도구와 결과 디렉토리](perf/README.md)

## 증거 자료

| 내용 | 위치 |
| --- | --- |
| 예산 정합성 9회의 회차별 판정과 Redis 결과 | [회차별 예산 표](perf/results/RESULTS.md#예산-정합성) · [검증 JSON 예시](perf/results/oversell-pc2-r2000-b20000-run1/verify-result.json) |
| 3개 캠페인 조건의 처리 용량·지연·CPU·Redis 명령 | [처리 용량 표](perf/results/RESULTS.md#처리-용량과-병목) · [상세 기준선](perf/results/BASELINE-pc2.md) |
| 지속 부하와 미환불 예약 | [700 req/s](perf/results/sustained-pc2-c10-r700-run1/sustained-summary.json) · [750 req/s](perf/results/sustained-pc2-c10-r750-run1/sustained-summary.json) |
| 2026년 10월 기준선의 원본 k6 출력·컨테이너 CPU 샘플·호스트 기록 | [GitHub Release 본문의 원본 ZIP](https://github.com/ChangsikChoi/my-rtb/releases/tag/perf-results-2026-10) |

저장소에는 회차별 `env.json`, 단계 요약, 스레드 CPU·Redis 명령 통계 등이 있습니다. 원본 `bidder.log` 대신 회차별 로그 요약과 환불 분석에 쓴 분 단위 집계가 남아 있습니다.
