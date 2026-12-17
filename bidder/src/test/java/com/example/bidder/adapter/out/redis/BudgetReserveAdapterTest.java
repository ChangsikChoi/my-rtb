package com.example.bidder.adapter.out.redis;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

@Testcontainers
@SpringBootTest
class BudgetReserveAdapterTest {

  @Container
  @ServiceConnection
  static GenericContainer<?> redis = new GenericContainer<>("redis:7")
      .withExposedPorts(6379);

  @Autowired
  private ReactiveStringRedisTemplate redisTemplate;
  @Autowired
  private BudgetReserveAdapter budgetReserveAdapter;

  @BeforeEach
  void setUp() {
    LettuceConnectionFactory factory = (LettuceConnectionFactory) redisTemplate.getConnectionFactory();
    assertThat(factory.getHostName()).isEqualTo(redis.getHost());
    assertThat(factory.getPort()).isEqualTo(redis.getMappedPort(6379));
    redisTemplate.getConnectionFactory().getReactiveConnection().serverCommands().flushAll().block();
  }

  @ParameterizedTest
  @CsvSource({"0, 0", "10, 0", "10, -1"})
  @DisplayName("예약액이 0 이하이면 잔액과 예약 합계를 유지하고 예약과 백업을 생성하지 않는다")
  void reserveBudget_nonPositiveAmount_leavesStateUnchanged(String balance, long amount) {
    String campaignId = "c1";
    String auctionId = "auction_1";
    String totalKey = RedisKeys.campaignTotalBudgetKey(campaignId);
    String reservedKey = RedisKeys.campaignReservedBudgetKey(campaignId);
    redisTemplate.opsForValue().set(totalKey, balance).block();
    redisTemplate.opsForValue().set(reservedKey, "7").block();

    StepVerifier.create(budgetReserveAdapter.reserveBudget(campaignId, auctionId, amount))
        .expectNext(false)
        .verifyComplete();

    assertThat(redisTemplate.opsForValue().get(totalKey).block()).isEqualTo(balance);
    assertThat(redisTemplate.opsForValue().get(reservedKey).block()).isEqualTo("7");
    assertThat(redisTemplate.hasKey(RedisKeys.reservationKey(auctionId)).block()).isFalse();
    assertThat(redisTemplate.hasKey(RedisKeys.reservationBackupKey(auctionId)).block()).isFalse();
  }

  @Test
  @DisplayName("잔액이 1 micro이면 1 micro 예약에 성공한다")
  void reserveBudget_oneMicro_reservesLastMicro() {
    String campaignId = "c1";
    String auctionId = "auction_1";
    String totalKey = RedisKeys.campaignTotalBudgetKey(campaignId);
    String reservedKey = RedisKeys.campaignReservedBudgetKey(campaignId);
    redisTemplate.opsForValue().set(totalKey, "1").block();
    redisTemplate.opsForValue().set(reservedKey, "7").block();

    StepVerifier.create(budgetReserveAdapter.reserveBudget(campaignId, auctionId, 1L))
        .expectNext(true)
        .verifyComplete();

    assertThat(redisTemplate.opsForValue().get(totalKey).block()).isEqualTo("0");
    assertThat(redisTemplate.opsForValue().get(reservedKey).block()).isEqualTo("8");
    assertThat(redisTemplate.opsForHash().get(RedisKeys.reservationKey(auctionId), "amount").block())
        .isEqualTo("1");
    assertThat(redisTemplate.opsForHash().get(RedisKeys.reservationBackupKey(auctionId), "amount").block())
        .isEqualTo("1");
  }

  @Test
  @DisplayName("예산이 충분하면 Lua 스크립트가 예산을 예약하고 true를 반환한다")
  void reserveBudget_budgetIsSufficient_returnTrue() {
    String auctionId = "auction_1";
    String campaignId = "c1";
    String reserveBudgetMicro = "150000";
    // 저장 결과 조회용 키 생성
    String totalKey = RedisKeys.campaignTotalBudgetKey(campaignId);
    String reservedKey = RedisKeys.campaignReservedBudgetKey(campaignId);
    String reservationKey = RedisKeys.reservationKey(auctionId);
    String reservationBackupKey = RedisKeys.reservationBackupKey(auctionId);

    // 초기 예산 설정
    redisTemplate.opsForValue().set(totalKey, "1000000").block();
    redisTemplate.opsForValue().set(reservedKey, "0").block();

    // 예산 예약 실행
    Mono<Boolean> resultMono = budgetReserveAdapter.reserveBudget(campaignId, auctionId, 150_000L);
    // 결과 검증용 데이터 조회 mono 생성
    Mono<String> totalBudget = redisTemplate.opsForValue().get(totalKey);
    Mono<String> reservedBudget = redisTemplate.opsForValue().get(reservedKey);
    Mono<Map<String, String>> reservation = redisTemplate.opsForHash()
        .entries(reservationKey)
        .collectMap(
            entry -> entry.getKey().toString(),
            entry -> entry.getValue().toString()
        );
    Mono<Map<String, String>> reservationBackup = redisTemplate.opsForHash()
        .entries(reservationBackupKey)
        .collectMap(
            entry -> entry.getKey().toString(),
            entry -> entry.getValue().toString()
        );

    // 결과 검증
    StepVerifier.create(resultMono)
        .expectNext(true)
        .verifyComplete();

    StepVerifier.create(totalBudget)
        .expectNext("850000")
        .verifyComplete();

    StepVerifier.create(reservedBudget)
        .expectNext(reserveBudgetMicro)
        .verifyComplete();

    StepVerifier.create(reservation)
        .assertNext(
            row -> {
              assertThat(row.get("campaignId")).isEqualTo(campaignId);
              assertThat(row.get("amount")).isEqualTo(reserveBudgetMicro);
            }
        )
        .verifyComplete();

    StepVerifier.create(reservationBackup)
        .assertNext(
            row -> {
              assertThat(row.get("campaignId")).isEqualTo(campaignId);
              assertThat(row.get("amount")).isEqualTo(reserveBudgetMicro);
            }
        )
        .verifyComplete();
  }

  @Test
  @DisplayName("예산이 충분하지 않으면 예산 예약을 하지않고 false를 반환한다")
  void reserveBudget_budgetIsNotSufficient_returnFalse() {
    String auctionId = "auction_1";
    String campaignId = "c1";
    // 저장 결과 조회용 키 생성
    String totalKey = RedisKeys.campaignTotalBudgetKey(campaignId);
    String reservedKey = RedisKeys.campaignReservedBudgetKey(campaignId);
    String reservationKey = RedisKeys.reservationKey(auctionId);
    String reservationBackupKey = RedisKeys.reservationBackupKey(auctionId);

    // 초기 예산 설정
    redisTemplate.opsForValue().set(totalKey, "100000").block();
    redisTemplate.opsForValue().set(reservedKey, "0").block();

    // 예산 예약 실행
    Mono<Boolean> resultMono = budgetReserveAdapter.reserveBudget(campaignId, auctionId, 200_000L);
    // 결과 검증용 데이터 조회 mono 생성
    Mono<String> totalBudget = redisTemplate.opsForValue().get(totalKey);
    Mono<String> reservedBudget = redisTemplate.opsForValue().get(reservedKey);
    Mono<Map<String, String>> reservation = redisTemplate.opsForHash()
        .entries(reservationKey)
        .collectMap(
            entry -> entry.getKey().toString(),
            entry -> entry.getValue().toString()
        );
    Mono<Map<String, String>> reservationBackup = redisTemplate.opsForHash()
        .entries(reservationBackupKey)
        .collectMap(
            entry -> entry.getKey().toString(),
            entry -> entry.getValue().toString()
        );

    // 결과 검증
    StepVerifier.create(resultMono)
        .expectNext(false)
        .verifyComplete();

    StepVerifier.create(totalBudget)
        .expectNext("100000")
        .verifyComplete();

    StepVerifier.create(reservedBudget)
        .expectNext("0")
        .verifyComplete();

    StepVerifier.create(reservation)
        .assertNext(
            row -> assertThat(row).isEmpty()
        )
        .verifyComplete();

    StepVerifier.create(reservationBackup)
        .assertNext(
            row -> assertThat(row).isEmpty()
        )
        .verifyComplete();

  }
}
