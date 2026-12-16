package com.github.baek.footballobsbackend.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.lang.reflect.Method;

import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

class FixtureServiceTest {

    @Test
    void previousLineupUsesLastFinishedMatchByTeamAndYieldsToOfficialStarters() throws Exception {
        var mapper = new ObjectMapper();
        var client = org.mockito.Mockito.mock(com.github.baek.footballobsbackend.client.ApiFootballClient.class);
        var csv = org.mockito.Mockito.mock(com.github.baek.footballobsbackend.util.CsvLoader.class);
        var resolver = org.mockito.Mockito.mock(com.github.baek.footballobsbackend.util.KoResolver.class);
        var name = new com.github.baek.footballobsbackend.util.KoResolver.ResolvedName("Player", null);
        org.mockito.Mockito.when(resolver.resolvePlayerName(org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.anyString())).thenReturn(name);
        org.mockito.Mockito.when(resolver.resolveCoachName(org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.anyString())).thenReturn(name);
        org.mockito.Mockito.when(resolver.resolveCoachName(31L, "Previous"))
                .thenReturn(new com.github.baek.footballobsbackend.util.KoResolver.ResolvedName("이전 감독", "이전 감독 전체"));
        var service = new FixtureService(client, csv, resolver);
        var current = mapper.readTree("""
                {"fixture":{"timestamp":500},"teams":{"home":{"id":7},"away":{"id":8}},"lineups":[]}
                """);
        org.mockito.Mockito.when(client.getTeamFixtures(7L, false, false)).thenReturn(mapper.readTree("""
                [
                  {"fixture":{"id":1,"timestamp":100,"status":{"short":"FT"}},"teams":{"home":{"id":7}}},
                  {"fixture":{"id":2,"timestamp":300,"status":{"short":"PEN"}},"teams":{"away":{"id":7}}},
                  {"fixture":{"id":3,"timestamp":600,"status":{"short":"FT"}},"teams":{"home":{"id":7}}},
                  {"fixture":{"id":4,"timestamp":400,"status":{"short":"NS"}},"teams":{"home":{"id":7}}},
                  {"fixture":{"id":5,"timestamp":450,"status":{"short":"FT"}},"teams":{"home":{"id":7}}}
                ]
                """));
        var detail = mapper.readTree("""
                {"events":[{"type":"subst","team":{"id":7},"player":{"id":11},"assist":{"id":12,"name":"B"},"time":{"elapsed":60}},
                 {"type":"Goal","team":{"id":8},"player":{"id":99}}],
                 "players":[{"team":{"id":7},"players":[{"player":{"id":11},"statistics":[{"games":{"rating":"7.8"}}]}]}],
                 "lineups":[{"team":{"id":8},"startXI":[{"player":{"id":99}}]},
                  {"team":{"id":7},"coach":{"id":31,"name":"Previous"},"formation":"4-3-3","startXI":[{"player":{"id":11,"name":"A"}}],
                  "substitutes":[{"player":{"id":12,"name":"B"}}]}]}
                """);
        org.mockito.Mockito.when(client.getFixture(2L, false)).thenReturn(detail);
        var previous = service.resolveLineup(service.selectLineup(current, 5, 7, false), 7, java.util.Map.of());
        var source = previous.getPreviousFixture();
        assertThat(source.fixtureId()).isEqualTo(2L);
        assertThat(previous.getStartXi().getFirst().getPlayerId()).isEqualTo(11L);
        assertThat(previous.getSubstitutes().getFirst().getPlayerId()).isEqualTo(12L);
        assertThat(previous.getCoach().getCoachId()).isEqualTo(31L);
        assertThat(previous.getCoach().getName()).isEqualTo("이전 감독");
        assertThat(previous.getCoach().getNameKoLong()).isEqualTo("이전 감독 전체");
        assertThat(source.includesSubstitutes()).isTrue();
        assertThat(source.events()).hasSize(1);
        assertThat(source.events().getFirst().getSide()).isEqualTo("home");
        assertThat(source.events().getFirst().getType()).isEqualTo("subst");
        assertThat(source.playerStats().getFirst().playerId()).isEqualTo(11L);
        assertThat(source.playerStats().getFirst().rating()).isEqualTo("7.8");
        JsonNode jsonSource = mapper.valueToTree(previous).path("previousFixture");
        assertThat(jsonSource.path("fixtureId").asLong()).isEqualTo(2L);
        assertThat(jsonSource.has("startXi")).isFalse();
        assertThat(jsonSource.path("playerStats").get(0).has("shotsTotal")).isFalse();

        // 벤치만 먼저 공개되면 공식 교체 명단을 보존하고 선발에만 직전 경기 표시를 적용한다.
        var partial = mapper.readTree("""
                {"fixture":{"timestamp":500},"teams":{"home":{"id":7}},
                 "lineups":[{"team":{"id":7},"startXI":[],"substitutes":[{"player":{"id":77,"name":"C"}}]}]}
                """);
        var mixed = service.resolveLineup(service.selectLineup(partial, 5, 7, false), 7, java.util.Map.of());
        assertThat(mixed.getPreviousFixture().includesSubstitutes()).isFalse();
        assertThat(mixed.getCoach().getCoachId()).isEqualTo(31L);
        ((com.fasterxml.jackson.databind.node.ObjectNode) partial.path("lineups").get(0))
                .putObject("coach").put("id", 32).put("name", "Current");
        assertThat(service.resolveLineup(service.selectLineup(partial, 5, 7, false), 7, java.util.Map.of()).getCoach().getCoachId()).isEqualTo(32L);
        assertThat(mixed.getSubstitutes().getFirst().getPlayerId()).isEqualTo(77L);
        service.resolveLineup(service.selectLineup(current, 5, 7, false), 7, java.util.Map.of());
        ((com.fasterxml.jackson.databind.node.ObjectNode) current).set("lineups", detail.path("lineups"));
        assertThat(service.resolveLineup(service.selectLineup(current, 5, 7, false), 7, java.util.Map.of()).getPreviousFixture()).isNull();
        org.mockito.Mockito.verify(client).getTeamFixtures(7L, false, false);
        org.mockito.Mockito.verify(client).getFixture(2L, false);

        // 캐시가 비어 있어도 양 팀에 선발이 있으면 지난 경기 일정과 상세를 전혀 요청하지 않는다.
        var freshClient = org.mockito.Mockito.mock(com.github.baek.footballobsbackend.client.ApiFootballClient.class);
        var freshService = new FixtureService(freshClient, csv, resolver);
        for (long teamId : new long[]{7L, 8L}) {
            var official = freshService.resolveLineup(freshService.selectLineup(current, 5, teamId, false), 7, java.util.Map.of());
            assertThat(official.getStartXi()).hasSize(1);
            JsonNode json = mapper.valueToTree(official);
            assertThat(json.path("previousFixture").isNull()).isTrue();
            assertThat(json.has("previousStartXi")).isFalse();
        }
        org.mockito.Mockito.verifyNoInteractions(freshClient);
    }

    @Test
    void initialsUseBothDisplayedLineupsIncludingPreviousStartersAndOnlyTheSelectedBench() throws Exception {
        var mapper = new ObjectMapper();
        var client = org.mockito.Mockito.mock(com.github.baek.footballobsbackend.client.ApiFootballClient.class);
        var csv = org.mockito.Mockito.mock(com.github.baek.footballobsbackend.util.CsvLoader.class);
        org.mockito.Mockito.when(csv.getPlayerNameKo(284L)).thenReturn("Jo. 고메스");
        org.mockito.Mockito.when(csv.hasKoShortInitialCollision(284L)).thenReturn(true);
        org.mockito.Mockito.when(csv.getPlayerNameKo(285L)).thenReturn("Ju. 고메스");
        var service = new FixtureService(client, csv, new com.github.baek.footballobsbackend.util.KoResolver(csv));
        var previous = new PreviousLineupLookup.Source(1, mapper.readTree("""
                {"startXI":[{"player":{"id":284}}],"substitutes":[{"player":{"id":285}}]}
                """), mapper.createArrayNode(), mapper.createArrayNode());
        var currentBench = mapper.readTree("""
                {"substitutes":[{"player":{"id":284}}]}
                """);
        var home = new FixtureService.LineupSelection(currentBench, previous);
        var away = new FixtureService.LineupSelection(null, null);
        var names = service.lineupInitials(home, away);
        assertThat(names).containsEntry(284L, "J. 고메스");
        assertThat(service.resolveLineup(home, 7, names).getStartXi().getFirst().getName()).isEqualTo("J. 고메스");
        var both = new FixtureService.LineupSelection(null, previous);
        assertThat(service.lineupInitials(both, away)).doesNotContainKey(284L);
        var opponent = new FixtureService.LineupSelection(previous.lineup(), null);
        assertThat(service.lineupInitials(home, opponent)).doesNotContainKey(284L);
    }

    @Test
    void refreshReplacesEmptyPreviousLineupAcrossSeasonsAndPollingReusesIt() throws Exception {
        var mapper = new ObjectMapper();
        var client = org.mockito.Mockito.mock(com.github.baek.footballobsbackend.client.ApiFootballClient.class);
        var resolver = org.mockito.Mockito.mock(com.github.baek.footballobsbackend.util.KoResolver.class);
        var service = new FixtureService(client, org.mockito.Mockito.mock(com.github.baek.footballobsbackend.util.CsvLoader.class), resolver);
        var fixture = mapper.readTree("""
                {"fixture":{"id":5,"date":"2025-02-02T01:00:00+09:00","status":{"short":"NS"}},
                 "teams":{"home":{"id":7},"away":{"id":8}},"lineups":[],"events":[],"statistics":[],"players":[]}
                """);
        var day = java.time.LocalDate.of(2025, 2, 1);
        var recent = mapper.readTree("""
                [{"fixture":{"id":9,"date":"2025-04-02T00:00:00Z","status":{"short":"FT"}},"teams":{"home":{"id":7}}}]
                """);
        var older = mapper.readTree("""
                [{"fixture":{"id":2,"date":"2025-02-01T14:00:00Z","status":{"short":"AET"}},"teams":{"away":{"id":7}}},
                 {"fixture":{"id":3,"date":"2025-02-01T17:00:00Z","status":{"short":"FT"}},"teams":{"home":{"id":7}}}]
                """);
        org.mockito.Mockito.when(client.getFixture(5)).thenReturn(fixture);
        org.mockito.Mockito.when(client.getFixture(5, true)).thenReturn(fixture);
        for (boolean refresh : new boolean[]{false, true}) {
            org.mockito.Mockito.when(client.getTeamFixtures(7, false, refresh)).thenReturn(recent);
            org.mockito.Mockito.when(client.getTeamHistory(7, 2025, day, refresh)).thenReturn(mapper.createArrayNode());
            org.mockito.Mockito.when(client.getTeamHistory(7, 2024, day, refresh)).thenReturn(older);
        }
        org.mockito.Mockito.when(client.getFixture(2, false)).thenReturn(mapper.readTree("{\"lineups\":[]}"));
        org.mockito.Mockito.when(client.getFixture(2, true)).thenReturn(mapper.readTree("""
                {"lineups":[{"team":{"id":7},"formation":"4-3-3","startXI":[{"player":{"id":11,"name":"A"}}]}]}
                """));
        org.mockito.Mockito.when(resolver.resolvePlayerName(11, "A"))
                .thenReturn(new com.github.baek.footballobsbackend.util.KoResolver.ResolvedName("A", null));
        assertThat(service.getFixture(5).getHomeLineup()).isNull();
        assertThat(service.getFixture(5).getHomeLineup()).isNull();
        assertThat(service.getFixture(5, true).getHomeLineup().getPreviousFixture().fixtureId()).isEqualTo(2);
        assertThat(service.getFixture(5).getHomeLineup().getPreviousFixture().fixtureId()).isEqualTo(2);
        for (boolean refresh : new boolean[]{false, true}) {
            org.mockito.Mockito.verify(client).getTeamFixtures(7, false, refresh);
            org.mockito.Mockito.verify(client).getTeamHistory(7, 2024, day, refresh);
            org.mockito.Mockito.verify(client).getFixture(2, refresh);
        }
    }

    @Test
    void unavailablePreviousMatchDoesNotFailCurrentFixture() throws Exception {
        var client = org.mockito.Mockito.mock(com.github.baek.footballobsbackend.client.ApiFootballClient.class);
        org.mockito.Mockito.when(client.getTeamFixtures(7L, false, false)).thenThrow(new IllegalStateException());
        var data = new ObjectMapper().readTree("""
                {"fixture":{"date":"2026-12-16T12:00:00+09:00"}}
                """);
        var service = new FixtureService(client, null, null);
        assertThat(service.resolveLineup(service.selectLineup(data, 5, 7, false), 7, java.util.Map.of())).isNull();
    }


    @Test
    void missingFixtureThrowsNotFoundForNormalAndRefreshRequests() {
        var client = org.mockito.Mockito.mock(com.github.baek.footballobsbackend.client.ApiFootballClient.class);
        var service = new FixtureService(client, null, null);
        for (boolean refresh : new boolean[]{false, true}) {
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> service.getFixture(999L, refresh))
                    .isInstanceOf(com.github.baek.footballobsbackend.error.ApiException.class)
                    .extracting("errorCode")
                    .isEqualTo(com.github.baek.footballobsbackend.error.ErrorCode.FIXTURE_NOT_FOUND);
        }
    }

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    void resolveTeamColorsRunsFallbackThenPromotesNumberWhenPrimaryMissing() throws Exception {
        FixtureService fixtureService = new FixtureService(null, null, null);
        JsonNode colors = objectMapper.readTree("""
                {
                  "primary": null,
                  "number": "ffffff",
                  "border": null
                }
                """);

        Object teamColors = ReflectionTestUtils.invokeMethod(fixtureService, "resolveTeamColors", colors);

        assertThat(readAccessor(teamColors, "primary")).isEqualTo("ffffff");
        assertThat(readAccessor(teamColors, "number")).isEqualTo("000000");
    }

    // WCAG 대비 공식상 max(검정 대비, 흰색 대비)는 어떤 색이든 항상 4.58 이상이라
    // (두 대비 곡선이 만나는 최솟값 지점), MIN_TEXT_CONTRAST_RATIO(3.0)를 절대 못 밑돈다 —
    // 즉 bestReadableTextColor의 보색 반환 분기는 정상적인 hex 입력으로는 도달 불가능한
    // 방어 코드다. 이 테스트는 원래(검정/흰색 우선 단계가 추가되기 전) "번호 색 후보가 없으면
    // 보색을 쓴다"는 동작을 검증했지만, 지금은 primary가 어두운 색이면 흰색(대비 12.7)을
    // 먼저 채택하므로 기대값을 실제 동작(흰색)에 맞게 갱신했다.
    @Test
    void resolveTeamColorsUsesWhiteWhenNoNumberCandidateRemainsAndPrimaryIsDark() throws Exception {
        FixtureService fixtureService = new FixtureService(null, null, null);
        JsonNode colors = objectMapper.readTree("""
                {
                  "primary": "123456",
                  "number": null,
                  "border": null
                }
                """);

        Object teamColors = ReflectionTestUtils.invokeMethod(fixtureService, "resolveTeamColors", colors);

        assertThat(readAccessor(teamColors, "primary")).isEqualTo("123456");
        assertThat(readAccessor(teamColors, "number")).isEqualTo("ffffff");
    }

    @Test
    void resolveTeamColorsKeepsPrimaryAndUsesBorderWhenNumberIsTooSimilar() throws Exception {
        FixtureService fixtureService = new FixtureService(null, null, null);
        JsonNode colors = objectMapper.readTree("""
                {
                  "primary": "ffffff",
                  "number": "fffffe",
                  "border": "000000"
                }
                """);

        Object teamColors = ReflectionTestUtils.invokeMethod(fixtureService, "resolveTeamColors", colors);

        assertThat(readAccessor(teamColors, "primary")).isEqualTo("ffffff");
        assertThat(readAccessor(teamColors, "number")).isEqualTo("000000");
    }

    @Test
    void resolveTeamColorsUsesBorderBeforeNumberMissingComplement() throws Exception {
        FixtureService fixtureService = new FixtureService(null, null, null);
        JsonNode colors = objectMapper.readTree("""
                {
                  "primary": "123456",
                  "number": null,
                  "border": "ffffff"
                }
                """);

        Object teamColors = ReflectionTestUtils.invokeMethod(fixtureService, "resolveTeamColors", colors);

        assertThat(readAccessor(teamColors, "primary")).isEqualTo("123456");
        assertThat(readAccessor(teamColors, "number")).isEqualTo("ffffff");
    }

    @Test
    void resolveTeamColorsUsesPrimaryComplementWhenNumberAndBorderAreTooSimilar() throws Exception {
        FixtureService fixtureService = new FixtureService(null, null, null);
        JsonNode colors = objectMapper.readTree("""
                {
                  "primary": "ffffff",
                  "number": "fffffe",
                  "border": "fffffd"
                }
                """);

        Object teamColors = ReflectionTestUtils.invokeMethod(fixtureService, "resolveTeamColors", colors);

        assertThat(readAccessor(teamColors, "primary")).isEqualTo("ffffff");
        assertThat(readAccessor(teamColors, "number")).isEqualTo("000000");
    }

    @Test
    void propagatesRefreshThroughFixtureAndInjuryDependencies() throws Exception {
        var client = org.mockito.Mockito.mock(com.github.baek.footballobsbackend.client.ApiFootballClient.class);
        var csv = org.mockito.Mockito.mock(com.github.baek.footballobsbackend.util.CsvLoader.class);
        var resolver = org.mockito.Mockito.mock(com.github.baek.footballobsbackend.util.KoResolver.class);
        var service = new FixtureService(client, csv, resolver);
        org.mockito.Mockito.when(client.getFixture(1, true)).thenReturn(objectMapper.readTree("""
                {"fixture":{"id":1,"status":{"short":"1H"}},
                 "teams":{"home":{"id":85,"name":"Home"},"away":{"id":86,"name":"Away"}},
                 "goals":{"home":1,"away":0},"events":[],"lineups":[],"statistics":[],"players":[]}
                """));
        org.mockito.Mockito.when(client.getInjuries(1, true)).thenReturn(objectMapper.readTree("""
                [{"player":{"id":10,"name":"Player"},"team":{"id":85,"name":"Home"}}]
                """));
        org.mockito.Mockito.when(resolver.resolvePlayerName(10, "Player"))
                .thenReturn(new com.github.baek.footballobsbackend.util.KoResolver.ResolvedName("Player", null));
        assertThat(service.getFixture(1, true).getHomeInjuries()).hasSize(1);
        org.mockito.Mockito.verify(client).getFixture(1, true);
        org.mockito.Mockito.verify(client).getInjuries(1, true);
        org.mockito.Mockito.verify(client).getPlayerSquad(85, true);
        org.mockito.Mockito.verify(client).getPlayerSquad(86, true);
        org.mockito.Mockito.verify(client).getPlayerProfile(10, true);
        org.mockito.Mockito.verifyNoMoreInteractions(client);
    }

    private String readAccessor(Object target, String accessor) throws Exception {
        Method method = target.getClass().getDeclaredMethod(accessor);
        method.setAccessible(true);
        return (String) method.invoke(target);
    }
}