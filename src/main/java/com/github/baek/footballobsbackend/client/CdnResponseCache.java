package com.github.baek.footballobsbackend.client;

import com.fasterxml.jackson.databind.JsonNode;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.Expiry;
import com.github.benmanes.caffeine.cache.Ticker;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;

import java.net.URI;
import java.time.Clock;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * 쿼리까지 포함한 요청 URI별로 CDN 응답을 재사용한다.
 * 요청마다 정해진 시간을 새로 부여하지 않고 CDN이 허용한 수명 중 남은 시간만 보관한다.
 * 적중한 응답은 외부 호출과 호출 한도 차감을 모두 건너뛴다.
 */
final class CdnResponseCache {
    private final Cache<URI, Entry> entries;
    private final Clock clock;
    private final Ticker ticker;

    CdnResponseCache() {
        this(Clock.systemUTC(), Ticker.systemTicker());
    }

    /**
     * 실제 날짜를 읽는 시계와 경과 시간을 재는 시계를 분리한다.
     *
     * @param clock 서버의 현재 날짜와 HTTP Date를 비교하기 위한 시계
     * @param ticker 요청 소요 시간과 캐시 만료를 나노초 단위로 측정하는 시간원
     */
    CdnResponseCache(Clock clock, Ticker ticker) {
        this.clock = clock;
        this.ticker = ticker;
        // 현재 시각은 HTTP 날짜 비교에, 단조 증가하는 타이머는 요청 소요 시간과 만료 판정에 사용한다.
        // 이 캐시에는 서로 다른 두 제한이 있다.
        //   얼마나 많이 남길지는 응답의 추정 크기로 정한다. 선수 검색 한 페이지와
        //   경기 상세 한 건은 같은 한 항목이지만 차지하는 공간이 크게 다를 수 있다.
        //   얼마나 오래 남길지는 응답마다 CDN이 허용한 남은 시간으로 정한다.
        // 새로 받아 교체하면 새 응답의 수명을 쓰고 읽기만 하면 남은 시간을 그대로 돌려준다.
        // 읽을 때마다 최초 수명으로 되돌리면 계속 폴링하는 경기가 만료되지 않는다.
        this.entries = Caffeine.newBuilder()
                .maximumWeight(32 * 1024 * 1024)
                .weigher((URI key, Entry value) -> value.weight())
                .ticker(ticker)
                .expireAfter(new Expiry<URI, Entry>() {
                    public long expireAfterCreate(URI key, Entry value, long now) {
                        return value.ttlNanos();
                    }
                    public long expireAfterUpdate(URI key, Entry value, long now, long duration) {
                        return value.ttlNanos();
                    }
                    // 자주 조회하는 경기라고 해서 읽을 때마다 만료 시점을 연장하지 않는다.
                    public long expireAfterRead(URI key, Entry value, long now, long duration) {
                        return duration;
                    }
                })
                .build();
    }

    // 같은 URI의 동시 조회를 합치고, 호출자가 캐시 원본을 바꾸지 못하게 복사본을 반환한다.
    JsonNode get(URI uri, Supplier<ResponseEntity<JsonNode>> fetch) {
        return get(uri, fetch, false);
    }

    /**
     * 같은 주소의 응답을 공유하되 호출자가 수정할 수 있도록 본문은 복사해서 돌려준다.
     *
     * @param uri 쿼리 문자열까지 포함한 캐시 키. 팀이나 시즌이 달라지면 별도 항목이 된다.
     * @param fetch 실제로 CDN을 호출하는 함수. 일반 조회에서 캐시가 유효하면 실행하지 않는다.
     * @param refresh {@code false}면 같은 주소의 유효한 항목을 반환한다. {@code true}면 기존 값이 있어도 fetch를 실행한다.
     *     새 응답을 저장할 수 있는 기간은 그 응답의 헤더를 보고 다시 정한다.
     */
    JsonNode get(URI uri, Supplier<ResponseEntity<JsonNode>> fetch, boolean refresh) {
        java.util.function.Function<URI, Entry> load = key -> {
            long started = ticker.read();
            ResponseEntity<JsonNode> response = fetch.get();
            JsonNode body = response.getBody();
            // 선수 통계가 많은 경기와 짧은 일정 응답의 크기 차이를 반영하도록 직렬화 길이로 가중치를 추정한다.
            // 직렬화한 문자 수에 문자당 두 바이트와 항목당 고정 비용을 더한 근삿값이다.
            // 실제 JVM 객체 크기나 압축 전송 크기와 일치하는 값은 아니다.
            int weight = body == null ? 1 : (int) Math.min(Integer.MAX_VALUE,
                    256L + body.toString().length() * 2L);
            long ttl = remainingTtl(response, ticker.read() - started);
            if (uri.getPath().endsWith("/players/profiles") && uri.getRawQuery() != null
                    && uri.getRawQuery().contains("page=") && (body == null || !body.has("paging"))) ttl = 0;
            return new Entry(body, ttl, weight);
        };
        // 일반 get은 캐시 적중이면 load를 실행하지 않고, 미적중인 같은 URI의 동시 조회는 합친다.
        // 외부 제한 승인은 load 안의 fetch에서만 수행되므로 기다리는 요청마다 차감하지 않는다.
        // 수동 새로고침은 읽기를 건너뛰고 같은 키의 캐시를 원자적으로 갱신한다.
        // 명시적인 refresh 호출들은 순서대로 각자 새로 조회한다. 일반 get의 동시 병합과 다르다.
        // load가 제한 예외를 던지면 새 캐시 값은 기록되지 않고 기존 refresh 대상 항목도 유지된다.
        // 같은 URI에 일반 요청 두 개가 겹치면 첫 번째가 값을 만드는 동안 두 번째는 기다린다.
        // 강제 갱신은 기존 항목이 있어도 새로 읽는다. 먼저 지우고 다시 넣는 방식과 달리
        // 읽는 도중 예외가 나도 아직 만료되지 않은 기존 항목을 먼저 잃지 않는다.
        Entry entry = refresh ? entries.asMap().compute(uri, (key, old) -> load.apply(key))
                : entries.get(uri, load);
        return entry.body() == null ? null : entry.body().deepCopy();
    }

    // 브라우저용 max-age를 따르되 Age와 전송 시간을 빼서 TTL을 다시 시작하지 않는다.
    /**
     * 재사용 가능한 시간을 나노초 단위로 반환한다. 0이면 이번 응답만 전달하고 다음 요청에서 다시 조회한다.
     * 오류 본문이나 불완전한 페이지 정보를 정상 경기 데이터로 보관하지 않는다.
     *
     * @param response 본문과 캐시 관련 HTTP 헤더를 함께 담은 CDN 응답
     * @param responseDelay 요청 시작부터 응답을 받기까지 흐른 시간(나노초). Age 헤더는 초 단위이므로 변환해 더한다.
     */
    private long remainingTtl(ResponseEntity<JsonNode> response, long responseDelay) {
        JsonNode body = response.getBody();
        if (response.getStatusCode().value() != 200 || body == null
                || !body.path("response").isArray()
                || (!body.path("errors").isMissingNode() && !body.path("errors").isEmpty())) return 0;
        if (body.has("paging") && (!body.path("paging").path("current").isIntegralNumber()
                || !body.path("paging").path("total").isIntegralNumber()
                || body.path("paging").path("current").asInt() < 1
                || body.path("paging").path("total").asInt() < 0)) return 0;
        HttpHeaders headers = response.getHeaders();
        // 캐시 키에는 요청 헤더가 없다. 쿠키나 별도 헤더에 따라 달라지는 응답을 다른 요청과 공유하지 않는다.
        if (headers.containsKey(HttpHeaders.SET_COOKIE)
                || headers.getVary().stream().anyMatch(v -> !v.equalsIgnoreCase(HttpHeaders.ACCEPT_ENCODING))) return 0;
        String control = headers.getCacheControl();
        if (control == null) return 0;
        // max-age만 수명으로 쓰더라도 지시문은 끝까지 읽는다. 예를 들어
        // max-age=60, private라면 첫 값만 보고 공유 캐시에 저장해서는 안 된다.
        // 수명이 두 번 나오거나 숫자 해석이 불가능해도 보관을 포기한다.
        Long maxAge = null;
        try {
            for (String directive : control.split(",")) {
                String[] pair = directive.strip().split("=", 2);
                String name = pair[0].strip().toLowerCase(Locale.ROOT);
                if (name.equals("no-store") || name.equals("no-cache") || name.equals("private")) return 0;
                if (name.equals("max-age")) {
                    if (maxAge != null || pair.length != 2) return 0;
                    String value = pair[1].strip();
                    if (value.startsWith("\"") && value.endsWith("\"")) value = value.substring(1, value.length() - 1);
                    if (!value.matches("[0-9]+")) return 0;
                    maxAge = Long.parseLong(value);
                }
            }
            if (maxAge == null) return 0;
            String ageHeader = headers.getFirst(HttpHeaders.AGE);
            long age = ageHeader == null ? 0 : Long.parseLong(ageHeader.strip());
            if (age < 0) return 0;
            long date = headers.getDate();
            // 남은 수명 계산 예시. max-age가 60초이고 Date 기준으로 12초가 지났다고 하자.
            // Age가 15초이고 요청에 2초가 걸렸다면 두 번째 추정치는 17초다.
            // 두 값은 겹치는 시간을 재므로 합산하지 않는다. 더 오래된 쪽인 17초를 빼서
            // 43초만 보관한다. Date가 미래라면 시계 차이로 수명이 늘지 않게 0으로 제한한다.
            long apparentAge = date < 0 ? 0 : Math.max(0, clock.millis() - date);
            // Age와 max-age는 초, Clock은 밀리초, Ticker는 나노초를 쓴다.
            // 계산 중에는 밀리초로 맞추고 마지막에 만료 콜백이 받는 나노초로 돌려놓는다.
            // 과도하게 큰 헤더 값이 정수 범위를 넘으면 아래 예외 처리에서 보관 시간만 0으로 만든다.
            long correctedAge = Math.addExact(Math.multiplyExact(age, 1000),
                    TimeUnit.NANOSECONDS.toMillis(Math.max(0, responseDelay)));
            long remaining = Math.max(0, Math.subtractExact(Math.multiplyExact(maxAge, 1000),
                    Math.max(apparentAge, correctedAge)));
            return TimeUnit.MILLISECONDS.toNanos(remaining);
        } catch (IllegalArgumentException | ArithmeticException invalidHeader) {
            return 0;
        }
    }

    private record Entry(JsonNode body, long ttlNanos, int weight) {}
}
