package com.github.baek.footballobsbackend.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import com.fasterxml.jackson.databind.ObjectMapper;

class ShootoutCacheTest {
    private final AtomicLong clock = new AtomicLong();
    private final ShootoutCache cache = new ShootoutCache(clock::get);
    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void restoresOnlyShootoutForSameFixtureWithoutExtendingExpiry() throws Exception {
        var first = mapper.readTree("""
                {"fixture":{"status":{"short":"FT"}},"score":{"penalty":{"home":4,"away":5}},
                 "events":[{"type":"Card"},
                           {"type":"Goal","comments":"Penalty Shootout","detail":"Missed Penalty"},
                           {"type":"Goal","comments":"Penalty Shootout","detail":"Penalty"}]}
                """);
        var missing = mapper.readTree("""
                {"score":{"penalty":{"home":null,"away":null}},
                 "events":[{"type":"Goal","detail":"Penalty","comments":null}]}
                """);
        cache.resolve(1639883, first);
        clock.set(Duration.ofDays(13).toNanos());
        var restored = cache.resolve(1639883, missing);
        assertThat(restored.home()).isEqualTo(4);
        assertThat(restored.away()).isEqualTo(5);
        assertThat(restored.events().size()).isEqualTo(3);
        assertThat(restored.events().get(0)).isEqualTo(missing.path("events").get(0));
        assertThat(restored.events().get(1)).isEqualTo(first.path("events").get(1));
        assertThat(restored.events().get(2)).isEqualTo(first.path("events").get(2));
        assertThat(missing.path("events").size()).isOne();
        var other = cache.resolve(1639884, missing);
        assertThat(other.home()).isNull();
        assertThat(other.away()).isNull();
        assertThat(other.events().size()).isOne();
        clock.set(Duration.ofDays(14).toNanos());
        assertThat(cache.resolve(1639883, missing)).isEqualTo(other);
    }

    @Test
    void replacesCorrectionsAndExpiresFieldsIndependently() throws Exception {
        cache.resolve(1, mapper.readTree("""
                {"score":{"penalty":{"home":1,"away":2}},
                 "events":[{"type":"Goal","comments":"Penalty Shootout","detail":"Penalty"}]}
                """));
        clock.set(Duration.ofDays(1).toNanos());
        var partial = cache.resolve(1, mapper.readTree("""
                {"score":{"penalty":{"home":0}},"events":[]}
                """));
        assertThat(partial.home()).isZero();
        assertThat(partial.away()).isEqualTo(2);
        assertThat(partial.events().size()).isOne();
        var corrected = mapper.readTree("""
                {"events":[{"type":"Goal","comments":"Penalty Shootout","detail":"Missed Penalty"}]}
                """);
        assertThat(cache.resolve(1, corrected).events()).isEqualTo(corrected.path("events"));
        clock.set(Duration.ofDays(14).toNanos());
        var result = cache.resolve(1, mapper.createObjectNode());
        assertThat(result.home()).isZero();
        assertThat(result.away()).isNull();
        assertThat(result.events()).isEqualTo(corrected.path("events"));
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void logsOnlyRestoredScoresAndSuppressesRepeatedPolls(CapturedOutput output) throws Exception {
        var original = mapper.readTree("""
                {"score":{"penalty":{"home":0,"away":1}},
                 "events":[{"type":"Goal","comments":"Penalty Shootout","detail":"Penalty"}]}
                """);
        var scoresOnly = original.deepCopy();
        ((com.fasterxml.jackson.databind.node.ObjectNode) scoresOnly).remove("events");
        cache.resolve(1, original);
        assertThat(cache.resolve(1, scoresOnly).events()).isEqualTo(original.path("events"));
        cache.resolve(2, mapper.createObjectNode());
        assertThat(output.getAll()).doesNotContain("[SHOOTOUT_RESTORED]");
        cache.resolve(1, mapper.createObjectNode());
        cache.resolve(1, mapper.createObjectNode());
        String tag = "[SHOOTOUT_RESTORED] fixtureId=1 source=CAFFEINE home=0 away=1 events=1";
        assertThat(output.getAll()).containsOnlyOnce(tag);
        cache.resolve(1, original);
        cache.resolve(1, mapper.createObjectNode());
        assertThat(output.getAll().lines().filter(line -> line.contains(tag)).count()).isEqualTo(2);
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void unavailableRedisFallsBackToLocalCache(CapturedOutput output) throws Exception {
        var offline = new ShootoutCache("redis://127.0.0.1:1", mapper);
        try {
            offline.resolve(1, mapper.readTree("""
                    {"score":{"penalty":{"home":4,"away":5}}}
                    """));
            assertThat(output.getAll()).doesNotContain("[SHOOTOUT_SAVED]");
            assertThat(offline.resolve(1, mapper.createObjectNode()).away()).isEqualTo(5);
            assertThat(output.getAll()).contains("[SHOOTOUT_RESTORED] fixtureId=1 source=CAFFEINE home=4 away=5 events=-");
        } finally {
            offline.close();
        }
    }

    @Test
    @org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable(named = "TEST_REDIS_PORT", matches = "[0-9]+")
    @ExtendWith(OutputCaptureExtension.class)
    void newInstanceRestoresFromLocalRedisWithIndependentExpiry(CapturedOutput output) throws Exception {
        String url = "redis://127.0.0.1:" + System.getenv("TEST_REDIS_PORT");
        long id = java.util.concurrent.ThreadLocalRandom.current().nextLong(1, Long.MAX_VALUE);
        String prefix = "shootout:" + id + ":";
        var first = new ShootoutCache(url, mapper);
        var second = new ShootoutCache(url, mapper);
        try (var client = new redis.clients.jedis.Jedis(java.net.URI.create(url))) {
            try {
                var original = mapper.readTree("""
                        {"score":{"penalty":{"home":4,"away":5}},
                         "events":[{"type":"Goal","comments":"Penalty Shootout","detail":"Penalty"}]}
                        """);
                String tag = "[SHOOTOUT_SAVED] fixtureId=" + id;
                first.resolve(id, original);
                first.resolve(id, original);
                second.resolve(id, mapper.createObjectNode());
                second.resolve(id, mapper.createObjectNode());
                String restoredTag = "[SHOOTOUT_RESTORED] fixtureId=" + id;
                assertThat(output.getAll()).containsOnlyOnce(restoredTag + " source=REDIS home=4 away=5 events=1");
                assertThat(output.getAll()).containsOnlyOnce(tag)
                        .contains(tag + " home=4 away=5 events=1 ttlSeconds=1209600")
                        .doesNotContain(url, "Penalty Shootout");
                original.at("/events/0").withObject("").put("detail", "Missed Penalty");
                first.resolve(id, original);
                assertThat(output.getAll().lines().filter(line -> line.contains(tag)).count()).isEqualTo(2);
                assertThat(client.ttl(prefix + "home")).isBetween(1209590L, 1209600L);
                client.expire(prefix + "away", 60);
                var restored = second.resolve(id, mapper.readTree("""
                        {"score":{"penalty":{"home":0}}}
                        """));
                assertThat(output.getAll()).contains(tag + " home=0 away=- events=- ttlSeconds=1209600");
                assertThat(output.getAll()).contains(restoredTag + " source=REDIS home=- away=5 events=1");
                assertThat(restored.home()).isZero();
                assertThat(restored.away()).isEqualTo(5);
                assertThat(restored.events()).isEqualTo(original.path("events"));
                assertThat(client.ttl(prefix + "away")).isBetween(1L, 60L);
                assertThat(client.get(prefix + "home")).isEqualTo("0");
                client.del(prefix + "home");
                second.resolve(id, mapper.createObjectNode());
                assertThat(output.getAll()).contains(restoredTag + " source=CAFFEINE home=0 away=- events=-");
            } finally {
                client.del(prefix + "home", prefix + "away", prefix + "events");
            }
        } finally {
            first.close();
            second.close();
        }
    }
}
