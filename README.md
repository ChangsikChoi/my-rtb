# My RTB

Java 17과 Spring Boot로 캠페인 관리부터 실시간 광고 입찰(RTB), 낙찰·노출·클릭 추적과 이벤트 저장까지 구현한 개인 프로젝트입니다. 동시 입찰이 같은 예산을 중복 사용하지 않도록 입찰 시점에 예산을 예약합니다. 부하 테스트에서 캠페인 상세 조회가 병목으로 드러나, 활성 여부와 잔액은 Redis에서 확인하고 상세 설정만 로컬에서 재사용하도록 개선했습니다.

| 기술 과제 | 구현 및 검증 결과 | 근거 |
| --- | --- | --- |
| 캠페인 조회 | Caffeine 적용 후 요청당 `HGETALL` **100 → 0.200회**, p99 **9.145 → 4.532ms**, 완료 요청당 bidder CPU 시간 **56.4% 감소** | [정상 부하 비교](perf/results/CAMPAIGN-CACHE-100.md) |
| 동시 예산 예약 | Redis Lua로 잔액 확인과 차감을 한 번에 처리했습니다. 기존 실험 9회에서 성공 입찰 **75,300건**을 집계했고, 매회 예산 용량 초과 없이 종료 잔액이 일치했습니다. | [회차별 검증](perf/results/RESULTS.md#예산-정합성) |
| 이벤트 저장 | Kafka로 입찰 응답과 로그 저장을 분리하고, 저장 실패 시 재시도와 DLT 처리를 적용했습니다. | [실패 처리 테스트](log-consumer/src/test/java/com/example/log_consumer/consumer/BiddingLogKafkaRetryDltTest.java) |

두 실험은 로컬 Docker의 단일 bidder·Redis 환경에서 진행했습니다. 조회 성능은 활성 캠페인 100개·목표 100 req/s에서 비교했고, 예산 실험은 예약액 검증 강화와 캐시 도입 전에 별도로 진행했습니다.

## 아키텍처

관리·입찰·이벤트 저장을 세 서비스로 나눴습니다. bidder의 입찰 로직은 포트·어댑터를 통해 Redis와 Kafka를 사용합니다.

| 구성 요소 | 역할 | 주요 기술 |
| --- | --- | --- |
| `ad_manager` | 캠페인·타겟·소재를 PostgreSQL에 저장하고, 활성화 시 Redis의 입찰용 데이터와 초기 예산을 준비 | Spring MVC, Spring Data JPA, PostgreSQL |
| `bidder` | 타겟 평가와 입찰, Redis 예산 예약·확정·반환, 후속 이벤트 추적·발행 | Spring WebFlux, Reactor, Caffeine, Reactive Redis/Lettuce, Redis Lua, Spring Kafka |
| `log-consumer` | 네 이벤트 토픽 소비, PostgreSQL 적재, 저장 실패의 retry·DLT | Spring Kafka, Avro, Schema Registry, Spring Data JPA |
| 로컬 인프라 | 세 애플리케이션과 PostgreSQL 15, Redis 7, Kafka(KRaft), Schema Registry를 함께 실행 | Docker Compose |

```mermaid
flowchart LR
    A["캠페인 등록·활성화"] --> M["ad_manager"]
    M --> P[("PostgreSQL<br/>캠페인 설정·이벤트 로그")]
    M --> R[("Redis<br/>입찰용 캠페인·예산·추적")]
    Q["입찰·낙찰·노출·클릭 요청"] --> B["bidder<br/>Caffeine 로컬 캐시"]
    B <--> R
    B -->|"Avro 비동기 발행"| K[("Kafka")]
    K <-->|"소비·retry·DLT"| L["log-consumer"]
    L --> P
    B -.->|"스키마 등록·조회"| S["Schema Registry"]
    L -.->|"스키마 조회"| S
```

## 입찰 처리 흐름

[캠페인 관리 서비스](ad_manager/src/main/java/com/example/ad_manager/service/CampaignService.java)는 캠페인을 비활성 상태로 생성합니다. 활성화 시 DB 상태를 바꾼 뒤 Redis에 반영하고, 동기화에 실패하면 별도 트랜잭션으로 DB 상태 복구를 시도합니다.

1. `POST /dsp/bid`는 단일 `imp`를 받는 자체 JSON API입니다. [CampaignAdapter](bidder/src/main/java/com/example/bidder/adapter/out/redis/CampaignAdapter.java)가 Redis에서 활성 ID를 읽고, 캐시에 없는 상세 정보만 Redis Hash에서 가져옵니다.
2. [BidService](bidder/src/main/java/com/example/bidder/application/service/BidService.java)는 집행 기간·최저 입찰가·OS·국가·나이·소재 크기를 평가한 뒤 목표 CPM이 높은 순으로 예약을 시도합니다. 잔액이 부족하면 차순위로 넘어가고, 예약에 성공한 후보가 없으면 204를 반환합니다.
3. 첫 예약 성공 건으로 응답을 구성하고 내부 `auctionId`로 [추적 정보](bidder/src/main/java/com/example/bidder/adapter/out/redis/AuctionTrackingAdapter.java)를 저장합니다. 저장 후 Kafka 발행을 비동기로 시작하고, 발행 완료를 기다리지 않고 낙찰 URL과 광고 마크업을 반환합니다.

## 캠페인 상세 조회 최적화

[캐시 적용 전 기준선](performance-verification.md#2-처리-용량과-병목)에서 활성 캠페인이 10개에서 1,000개로 늘자 요청당 `HGETALL`도 10회에서 1,000회로 늘었습니다. 60초 단계에서 세 번 모두 지연·드롭·오류 기준을 통과한 최고 목표 요청률은 각각 750, 18 req/s였습니다. Hash 조회는 병행할 수 있습니다. 1,000개·18 req/s 조건에서 Redis 서버는 약 0.31코어, 가장 바쁜 Lettuce 스레드는 약 0.84코어를 사용해 반복 조회와 응답 처리에 주목했습니다. 디코딩과 객체 변환 비용은 따로 측정하지 않았습니다.

- **상세 설정**은 bidder 인스턴스별 Caffeine `AsyncCache`에 최대 5,000개까지 저장합니다. 같은 ID의 동시 미스는 진행 중인 조회를 공유하고, 실패 항목이 제거되면 다음 요청에서 다시 조회합니다. 쓰기 완료 후 5초간 유효하므로 Redis Hash를 직접 바꾸면 만료 전까지 이전 설정을 사용할 수 있습니다.
- **활성 여부**는 매 요청 `SMEMBERS`로 확인합니다. 비활성화로 목록에서 빠진 ID는 캐시에 남아도 다음 조회에서 제외됩니다. 이미 ID를 읽은 요청은 계속 진행할 수 있습니다.
- **가용 예산**은 예약 순간 Redis Lua가 확인합니다. 캐시의 잔액 필드는 사용하지 않습니다. 활성 캠페인 전체 순회와 조건 평가, 후보 정렬 비용은 남습니다.

### 동일 부하에서의 비용과 지연

M4 MacBook Air 저전력 모드에서 bidder 2 vCPU·1 GiB, Redis 1 vCPU·512 MiB로 제한했습니다. 활성 캠페인 100개에 목표 100 req/s로 180초씩 전후 각 3회 측정했습니다. 본 측정에서 양쪽 모두 54,002건이 HTTP 200으로 완료됐고 드롭·오류·미입찰은 없었습니다.

| 지표별 회차 중앙값 | 적용 전 | 적용 후 | 감소율 |
| --- | ---: | ---: | ---: |
| p99 응답시간 | 9.145ms | 4.532ms | 50.4% |
| 완료 요청당 bidder CPU 시간 | 6.144ms | 2.680ms | 56.4% |
| 완료 요청당 `HGETALL` | 100회 | 0.200회 | 99.8% |

[회차별 측정값](perf/results/CAMPAIGN-CACHE-100.tsv)에서 계산한 99.8%는 명령 수 감소율입니다. 캐시 적중률은 수집하지 않았습니다.

[별도 포화 부하 실험](perf/results/CAMPAIGN-CACHE.md)에서는 캠페인 100개·목표 225 req/s에서 실제 완료 처리량 중앙값이 146.79 → 225.01 req/s로 늘고 드롭률은 31.64% → 0%로 낮아졌습니다. 적용 후 3회 모두 기준을 통과했습니다. 최대 처리량과 적용 후 1,000개 조건은 측정하지 않았습니다.

## 예산 예약·확정·반환

동시 요청이 같은 잔액을 읽고 각각 차감하는 경쟁을 막기 위해 잔액 확인과 상태 변경을 하나의 Redis Lua 실행으로 묶었습니다. 입찰 경로에서는 정수 micro 단위를 쓰며, 예약액은 micro 단위 목표 CPM을 1,000으로 나눈 정수 몫입니다.

| 상태 전이 | 실행 내용 |
| --- | --- |
| 예약 | 예약액이 0 micro 이하이거나 잔액이 부족하면 변경 없이 거절합니다. 성공하면 가용 잔액을 줄이고 예약 합계를 늘립니다. `auctionId`별 예약 키(30초 TTL)와 반환용 backup을 저장합니다. [예약 Lua](bidder/src/main/resources/lua/reserve_budget.lua) |
| 낙찰 확정 | 살아 있는 예약의 금액을 예약 합계에서 빼고 예약과 backup을 삭제합니다. 가용 잔액은 예약에서 이미 차감했습니다. [확정 Lua](bidder/src/main/resources/lua/confirm_budget.lua) |
| 만료 반환 | Redis 키 만료 통지를 받은 리스너가 backup을 읽어 예약 합계를 줄이고 가용 잔액을 복원한 뒤 backup을 삭제합니다. [반환 Lua](bidder/src/main/resources/lua/refund_budget.lua) · [만료 처리](bidder/src/main/java/com/example/bidder/adapter/out/redis/RedisExpiredKeyHandler.java) |

원자성 범위는 **정상 실행된 단일 Redis 스크립트 안**입니다. 확정·반환이 성공한 뒤에는 해당 키가 삭제되어 같은 예약을 다시 확정·반환하지 않습니다. 30초 이후 들어온 win은 예약 키가 사라지면 확정할 수 없습니다. HTTP 204만으로는 확정 여부를 구분할 수 없습니다. 만료 통지가 늦거나 구독 중단으로 유실되면 가용 예산이 묶일 수 있습니다. Redis 장애 이후 잔액 재구성, 자동 대사, Redis와 Kafka·PostgreSQL을 묶는 트랜잭션은 구현 범위 밖입니다.

[기존 예산 실험](performance-verification.md#1-예산-정합성)은 캠페인 1개에 20초씩 세 조건을 각 3회 적용했습니다. 목표 2,000 req/s에서는 실제 완료 처리량이 약 1,025~1,606 req/s였고 회차당 7,856~18,571건의 iteration이 시작되지 못했습니다. [캐시 적용 전 10분 실험](performance-verification.md#4-지속-부하에서-드러난-환불-경로-문제)에서는 캠페인 10개·목표 700 req/s에서 정상 예약을 포함한 미환불 예약 추정치가 39,478건에서 98,857건으로 늘었습니다.

## 이벤트 전달과 실패 처리

`bidding-log`, `win-log`, `impression-log`, `click-log`를 Avro로 발행하고 Schema Registry로 스키마를 관리합니다. 입찰 추적 정보가 저장되면 입찰 이벤트를, 예약 확정이 성공하면 낙찰 이벤트를 발행합니다. `auctionId`는 추적과 파티션 선택에 사용되며 순서 보장 범위는 동일 토픽·파티션에 기록된 순서입니다. [발행 코드](bidder/src/main/java/com/example/bidder/adapter/out/messaging) · [Avro 스키마](bidder/src/main/avro)

소비자는 재시도 가능한 저장 실패를 retry 토픽으로 보내고, 기본 총 3회 시도 후 DLT에 넘깁니다. DLT에서 원본 토픽·오프셋·예외·추적 ID를 기록합니다. 역직렬화 오류는 로깅 후 건너뛰는 정책입니다. Redis 변경과 Kafka 비동기 발행 사이에는 이벤트가 유실될 수 있고, PostgreSQL 저장과 offset 커밋 사이의 재전달이나 중복 노출·클릭으로 로그가 중복될 수 있습니다. DLT에 도달한 메시지는 자동으로 재처리하지 않으며, exactly-once는 보장하지 않습니다. [retry·DLT 설정](log-consumer/src/main/java/com/example/log_consumer/config/KafkaRetryTopicConfig.java) · [DLT 로거](log-consumer/src/main/java/com/example/log_consumer/consumer/DltLogHandler.java)

## 로컬 실행

**빈 데모 DB를 사용하는 격리된 로컬 환경에서 실행하세요.** [log-consumer 설정](log-consumer/src/main/resources/application.yml)의 `ddl-auto: create`가 로그 테이블을 다시 만들 수 있습니다. [Compose 설정](docker-compose.yml)의 기본 자격 증명은 다른 환경에서 재사용하지 마세요.

Docker 및 Compose v2가 필요합니다. 저장소 루트에서 실행하고 `docker compose ps`로 서비스를 확인합니다. PostgreSQL·Kafka·Schema Registry 초기화가 끝난 뒤 API를 호출합니다.

```bash
docker compose up --build
```

호스트 포트는 관리 API `8088`, bidder `8080`, PostgreSQL `5432`, Redis `6379`, Kafka `9092`, Schema Registry `8081`입니다. 콜백 URL은 `localhost:8080`을 사용합니다.

### API 예시

현재 날짜가 집행 기간에 포함되도록 설정합니다. 생성 응답의 `id`를 다음 호출의 `{campaignId}`에 넣습니다. 아래 예제의 기대 응답은 생성 201 → 활성화 200 → 입찰 200입니다.

```bash
curl -i -X POST http://localhost:8088/api/campaigns \
  -H 'Content-Type: application/json' \
  -d '{
    "name": "sample-campaign",
    "targetCpm": 1000,
    "budget": 10000,
    "startDate": "2026-01-01",
    "endDate": "2027-12-31",
    "target": {"os": "Android", "country": "KR", "minAge": 20, "maxAge": 40},
    "creative": {
      "name": "sample-creative",
      "imageUrl": "https://example.com/ad.png",
      "clickUrl": "https://example.com",
      "width": 300,
      "height": 250
    }
  }'

curl -i -X PATCH http://localhost:8088/api/campaigns/{campaignId}/activate

curl -i -X POST http://localhost:8080/dsp/bid \
  -H 'Content-Type: application/json' \
  -d '{
    "id": "request-1",
    "imp": {"bidFloor": 500, "placementId": "placement-1", "width": 300, "height": 250},
    "device": {"ip": "127.0.0.1", "country": "KR", "os": "Android"},
    "user": {"age": 30}
  }'
```

입찰 직후 응답의 `winUrl`을 호출합니다. TTL 30초는 예약을 만든 시점부터 시작합니다. HTTP 응답은 204이며, 실제 확정은 Redis 가용·예약 잔액과 비동기 적재된 `win_log`에서 확인할 수 있습니다.

### 테스트

[예산 예약 테스트](bidder/src/test/java/com/example/bidder/adapter/out/redis/BudgetReserveAdapterTest.java)는 금액 경계값과 거절 시 Redis 상태를, [캐시 테스트](bidder/src/test/java/com/example/bidder/adapter/out/redis/CampaignAdapterTest.java)는 비활성 제외·만료·동시 조회 공유·실패 후 재조회를 검증합니다.

각 모듈은 독립 Gradle 프로젝트입니다. JDK 17과 Docker를 준비하면 Testcontainers 기반 테스트를 실행할 수 있습니다.

```bash
(cd ad_manager && ./gradlew test)
(cd bidder && ./gradlew test)
(cd log-consumer && ./gradlew test)
```

**부하 재현은 별도 로컬 환경에서 실행하세요.** 성능 스크립트의 회차 초기화는 `docker compose down -v --remove-orphans`를 호출해 해당 Compose 프로젝트의 PostgreSQL·Kafka 볼륨을 삭제합니다. [부하 테스트 실행 안내](performance-verification.md#7-재현-방법) · [측정 도구](perf/README.md) · [프로젝트 설계 이력](project-history-and-decisions.md)
