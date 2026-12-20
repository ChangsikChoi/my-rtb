package com.example.bidder.adapter.out.redis;

import com.example.bidder.domain.model.Campaign;
import com.example.bidder.domain.model.Creative;
import com.example.bidder.domain.model.Creative.CreativeBuilder;
import com.example.bidder.domain.model.Target;
import com.example.bidder.domain.model.Target.TargetBuilder;
import com.example.bidder.domain.port.out.LoadCampaignPort;
import com.github.benmanes.caffeine.cache.AsyncCache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.Ticker;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Map;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

@Component
public class CampaignAdapter implements LoadCampaignPort {

  private final ReactiveStringRedisTemplate redisTemplate;
  private final AsyncCache<String, Campaign> details;

  @Autowired
  public CampaignAdapter(ReactiveStringRedisTemplate redisTemplate) {
    this(redisTemplate, Ticker.systemTicker(), 5_000);
  }

  CampaignAdapter(ReactiveStringRedisTemplate redisTemplate, Ticker ticker, int maximumSize) {
    this.redisTemplate = redisTemplate;
    this.details = Caffeine.newBuilder()
        .maximumSize(maximumSize)
        .expireAfterWrite(Duration.ofSeconds(5))
        .ticker(ticker)
        .buildAsync();
  }

  @Override
  public Flux<Campaign> loadCampaign() {
    // 레디스 등록 활성화 상태 캠페인 목록 조회
    return redisTemplate.opsForSet()
        .members(RedisKeys.CAMPAIGN_LIST_KEY)
        // 한 요청의 취소가 같은 ID를 기다리는 다른 요청의 조회를 취소하지 않도록 한다.
        .flatMap(id -> Mono.fromFuture(
            () -> details.get(id, (key, executor) -> loadDetail(key).toFuture()), true));
  }

  private Mono<Campaign> loadDetail(String id) {
    return redisTemplate.<String, String>opsForHash()
        .entries(RedisKeys.campaignKey(id))
        .collectMap(Map.Entry::getKey, Map.Entry::getValue)
        .map(this::mapToDomain);
  }

  private Campaign mapToDomain(Map<String, String> hash) {
    TargetBuilder targetBuilder = Target.builder()
        .os(hash.get("target.os"))
        .country(hash.get("target.country"));

    if (hash.get("target.minAge") != null) {
      targetBuilder.minAge(Integer.parseInt(hash.get("target.minAge")));
    }
    if (hash.get("target.maxAge") != null) {
      targetBuilder.maxAge(Integer.parseInt(hash.get("target.maxAge")));
    }

    CreativeBuilder creativeBuilder = Creative.builder()
        .id(hash.get("creative.id"))
        .imageUrl(hash.get("creative.imageUrl"))
        .clickUrl(hash.get("creative.clickUrl"));

    if (hash.get("creative.width") != null) {
      creativeBuilder.width(Integer.parseInt(hash.get("creative.width")));
    }
    if (hash.get("creative.height") != null) {
      creativeBuilder.height(Integer.parseInt(hash.get("creative.height")));
    }

    DateTimeFormatter dateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMMddHHmmss");
    return Campaign.builder()
        .id(hash.get("id"))
        .name(hash.get("name"))
        .startDate(LocalDateTime.parse(hash.get("startDate"), dateTimeFormatter))
        .endDate(LocalDateTime.parse(hash.get("endDate"), dateTimeFormatter))
        .targetCpmMicro(Long.parseLong(hash.get("targetCpmMicro")))
        .budgetMicro(Long.parseLong(hash.get("budgetMicro")))
        .remainingBudgetMicro(Long.parseLong(hash.get("remainingBudgetMicro")))
        .target(targetBuilder.build())
        .creative(creativeBuilder.build())
        .build();
  }
}
