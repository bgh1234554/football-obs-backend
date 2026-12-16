package com.github.baek.footballobsbackend.util;

import com.fasterxml.jackson.databind.JsonNode;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * API Football 응답의 이름/URL 값을 한글화하거나 CDN URL로 변환하는 유틸리티.
 *
 * [원칙]
 * - 한글 이름이 있으면 사용, 없으면 CSV 영문 이름 우선, 그것도 없으면 API 영문 이름.
 * - CSV 영문 이름과 API 영문 이름이 다르면 [CSV_SHORT_NAME_DIFF] 로그 (앱 실행 중 1회).
 * - 한글 이름이 없을 때마다 [KO_XXX_NEEDED] 로그 → CSV 업데이트 신호.
 * - 모든 미디어 URL은 자체 Media CDN으로 도메인 치환.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class KoResolver {

    private final CsvLoader csvLoader;
    private final Set<String> loggedShortNameDiffs = ConcurrentHashMap.newKeySet();

    @Value("${api.media-cdn-url}")
    private String mediaCdnUrl;

    // ──────────────────────────────────────────────
    // CDN URL 치환
    // ──────────────────────────────────────────────

    /**
     * API Football 미디어 URL의 도메인을 자체 Media CDN으로 치환.
     * ex) https://media.api-sports.io/... → https://media-handle-obsoverlay.b-cdn.net/...
     */
    public String toMediaCdnUrl(String apiUrl) {
        if (apiUrl == null || apiUrl.isBlank()) return null;
        return apiUrl.replace("https://media.api-sports.io", mediaCdnUrl);
    }

    /**
     * 선수 ID로 Media CDN 프로필 사진 URL을 직접 구성.
     * lineup API 응답엔 photo 필드가 없어 ID 기반으로 빌드.
     */
    public String buildPlayerPhotoUrl(long playerId) {
        return mediaCdnUrl + "/football/players/" + playerId + ".png";
    }

    // ──────────────────────────────────────────────
    // 팀 이름 / 로고
    // ──────────────────────────────────────────────

    /**
     * 팀 표시 이름 우선순위.
     * 1. teamId가 없으면 teams.csv team_name으로 ko_name 조회, 없으면 null
     * 2. teams.csv ko_name (한글 풀네임)
     * 3. teams.csv team_name (CSV 영문 — API와 다르면 diff 로그)
     * 4. API Football name + [KO_TEAM_NAME_NEEDED] 로그
     */
    public String resolveTeamName(long teamId, String apiName) {
        if (teamId <= 0) {
            String koByName = csvLoader.getTeamNameKoByName(apiName);
            if (koByName != null) return koByName;
            log.info("[KO_TEAM_NAME_NEEDED] id={}, name={}", teamId, apiName);
            return null;
        }

        String ko = csvLoader.getTeamNameKo(teamId);
        if (ko != null) return ko;
        String csvEnglish = csvLoader.getTeamEnglishName(teamId);
        if (csvEnglish != null) {
            logShortNameDiffOnce("team", teamId, apiName, csvEnglish);
            return csvEnglish;
        }
        // 연령대별/여자부 대표팀(예: "Korea Republic U22", "Korea Republic W")은 teams.csv에 개별
        // 등록이 없는 경우가 많음 — 접미사를 뗀 기준 팀명(예: "Korea Republic")이 등록돼 있으면
        // 그 한글 이름을 그대로 물려받는다.
        String[] baseRow = csvLoader.getTeamRowByAgeGroupBaseName(apiName);
        if (baseRow != null) {
            String baseKo = baseRow.length > 2 ? baseRow[2].trim() : "";
            if (!baseKo.isEmpty()) return baseKo;
        }
        log.info("[KO_TEAM_NAME_NEEDED] id={}, name={}", teamId, apiName);
        return apiName;
    }

    /**
     * 팀 단축명 우선순위.
     * ko_name_short → ko_name → (연령대/여자부 접미사 뗀 기준 팀의 ko_name_short/ko_name) → API 영문명 순 fallback.
     */
    public String resolveTeamNameShort(long teamId, String apiName) {
        String koShort = csvLoader.getTeamNameKoShort(teamId);
        if (koShort != null) return koShort;
        String ko = csvLoader.getTeamNameKo(teamId);
        if (ko != null) return ko;
        String[] baseRow = csvLoader.getTeamRowByAgeGroupBaseName(apiName);
        if (baseRow != null) {
            String baseKoShort = baseRow.length > 3 ? baseRow[3].trim() : "";
            if (!baseKoShort.isEmpty()) return baseKoShort;
            String baseKo = baseRow.length > 2 ? baseRow[2].trim() : "";
            if (!baseKo.isEmpty()) return baseKo;
        }
        return apiName;
    }

    /**
     * 팀 로고 URL 우선순위.
     * 1. logos.csv 커스텀 URL
     * 2. 연령대/여자부 접미사를 뗀 기준 팀의 logos.csv 커스텀 URL
     * 3. API URL을 Media CDN으로 치환 + [LOGO_NEEDED] 로그
     *
     * @param teamId 로고를 표시할 팀 ID
     * @param apiLogoUrl 직접 등록한 로고를 찾지 못했을 때 사용할 API 로고 주소
     * @param teamApiName API의 원문 팀명. 팀 ID만으로 찾지 못하면 연령대 표기를 이용해 기본 팀을 확인한다.
     */
    public String resolveLogoUrl(long teamId, String apiLogoUrl, String teamApiName) {
        String custom = csvLoader.getLogoUrl(teamId, teamApiName);
        if (custom != null) return custom;
        log.info("[LOGO_NEEDED] id={}, name={}", teamId, teamApiName);
        if (apiLogoUrl == null || apiLogoUrl.isBlank()) return null;
        return toMediaCdnUrl(apiLogoUrl);
    }

    // ──────────────────────────────────────────────
    // 리그 이름 / 로고
    // ──────────────────────────────────────────────

    /**
     * 리그 표시 이름 우선순위.
     * 1. leagues.csv league_name_ko
     * 2. leagues.csv league_name (CSV 영문 — API와 다르면 diff 로그)
     * 3. API Football name + [KO_LEAGUE_NAME_NEEDED] 로그
     */
    public String resolveLeagueName(long leagueId, String apiName) {
        if (leagueId <= 0) {
            String byName = resolveLeagueNameByName(apiName);
            if (byName != null) return byName;
            log.info("[KO_LEAGUE_NAME_NEEDED] id={}, name={}", leagueId, apiName);
            return apiName;
        }

        String ko = csvLoader.getLeagueNameKo(leagueId);
        if (ko != null) return ko;
        String csvEnglish = csvLoader.getLeagueName(leagueId);
        if (csvEnglish != null) {
            logShortNameDiffOnce("league", leagueId, apiName, csvEnglish);
            return csvEnglish;
        }
        String byName = resolveLeagueNameByName(apiName);
        if (byName != null) return byName;
        log.info("[KO_LEAGUE_NAME_NEEDED] id={}, name={}", leagueId, apiName);
        return apiName;
    }

    /**
     * 대회 ID가 생략될 수 있는 통계 응답을 처리한다.
     *
     * @param leagueId 대회 ID. {@code null}이면 ID가 없는 경우와 같은 경로로 원문 이름을 확인한다.
     * @param apiName 대회 이름을 찾을 때 비교할 API 원문
     */
    public String resolveLeagueName(Integer leagueId, String apiName) {
        return leagueId == null ? resolveLeagueName(0L, apiName) : resolveLeagueName(leagueId.longValue(), apiName);
    }

    private String resolveLeagueNameByName(String apiName) {
        String ko = csvLoader.getLeagueNameKoByName(apiName);
        if (ko != null) return ko;
        return csvLoader.getLeagueNameByName(apiName);
    }

    /**
     * 리그 로고 URL 우선순위.
     * 1. leagues.csv logo_url 커스텀 URL
     * 2. API URL을 Media CDN으로 치환 + [LEAGUE_LOGO_NEEDED] 로그
     *
     * leagueId가 null인 비공식 대회는 커스텀 조회를 건너뛰고 CDN 치환만 적용.
     */
    public String resolveLeagueLogoUrl(Integer leagueId, String apiLogoUrl) {
        if (leagueId != null) {
            String custom = csvLoader.getLeagueLogoUrl(leagueId);
            if (custom != null) return custom;
            log.info("[LEAGUE_LOGO_NEEDED] id={}", leagueId);
        }
        return toMediaCdnUrl(apiLogoUrl);
    }

    // ──────────────────────────────────────────────
    // 경기장
    // ──────────────────────────────────────────────

    /**
     * 경기장 이름 한글화.
     *
     * [검색 전략]
     * 1. venue_id로 검색하고 같은 ID를 공유하는 경기장은 이름으로 구분한다.
     * 2. 이름으로 검색 (venue_id가 없는 경기장 대응)
     * 3. CSV에 없으면 [KO_VENUE_NAME_NEEDED] 로그 + API 영문명 반환
     */
    public String resolveVenueName(JsonNode venueNode) {
        String apiName = venueNode.path("name").asText(null);
        String city    = venueNode.path("city").asText(null);
        JsonNode idNode = venueNode.path("id");
        boolean hasApiId = !idNode.isNull() && !idNode.isMissingNode();

        String[] namedRow = csvLoader.getVenueRow(apiName);
        // 같은 ID가 여러 경기장에 쓰이면 API 이름까지 일치하는 행을 우선한다.
        if (hasApiId) {
            long id = idNode.asLong();
            String[] row = namedRow != null && Long.toString(id).equals(namedRow[0].trim())
                    ? namedRow : csvLoader.getVenueRowById(id);
            if (row != null) {
                String nameKo = row.length > 3 ? row[3].trim() : "";
                return nameKo.isEmpty() ? apiName : nameKo;
            }
        }
        // 2. 이름 검색
        if (namedRow != null) {
            String nameKo = namedRow.length > 3 ? namedRow[3].trim() : "";
            return nameKo.isEmpty() ? apiName : nameKo;
        }
        // 3. CSV 미등록
        if (hasApiId) {
            log.info("[KO_VENUE_NAME_NEEDED] id={}, name={}, city={}", idNode.asLong(), apiName, city);
        } else {
            log.info("[KO_VENUE_NAME_NEEDED] id not available, name={}, city={}", apiName, city);
        }
        return apiName;
    }

    /**
     * 경기장 도시명 한글화.
     * venues.csv city_name_ko(index 4)가 있으면 사용, 없으면 API 영문 도시명.
     */
    public String resolveVenueCity(JsonNode venueNode) {
        String[] row = csvLoader.getVenueRow(venueNode.path("name").asText(null));
        String koCity = (row != null && row.length > 4) ? row[4].trim() : "";
        return koCity.isEmpty() ? venueNode.path("city").asText(null) : koCity;
    }

    // ──────────────────────────────────────────────
    // 심판
    // ──────────────────────────────────────────────

    /**
     * API Football 심판 문자열("Anthony Taylor, England")을 표시용으로 변환.
     * 심판 정보 없으면 null 반환.
     *
     * @param refereeStr 이름만 있거나 이름 뒤에 쉼표와 국가가 붙은 원문. 예를 들어 {@code M. Oliver, England} 형식이다.
     */
    public String buildRefereeName(String refereeStr) {
        if (refereeStr == null || refereeStr.isBlank()) return null;

        // 주심 문자열은 이름만 오기도 하고 이름 뒤에 국가가 붙기도 한다.
        // 정확한 키를 찾을 때는 CSV가 두 형태를 모두 색인하므로 입력을 그대로 넘긴다.
        // 약어를 비교할 때는 국가가 성으로 해석되지 않도록 두 부분을 분리해서 넘긴다.
        int sep = refereeStr.indexOf(", ");
        if (sep < 0) {
            String nameKo  = csvLoader.getRefereeNameKo(refereeStr);
            String country = csvLoader.getRefereeCountry(refereeStr);
            if (nameKo == null) {
                nameKo = csvLoader.getRefereeNameKoFuzzy(refereeStr, country);
            }
            if (nameKo == null) {
                log.info("[KO_REFEREE_NAME_NEEDED] referee={}", refereeStr);
                return country != null ? refereeStr + " (" + country + ")" : refereeStr;
            }
            return country != null ? nameKo + " (" + country + ")" : nameKo;
        }

        String name    = refereeStr.substring(0, sep).trim();
        String country = refereeStr.substring(sep + 2).trim();
        if (country.isEmpty()) country = csvLoader.getRefereeCountry(refereeStr);

        String nameKo = csvLoader.getRefereeNameKo(refereeStr);
        if (nameKo == null) {
            nameKo = csvLoader.getRefereeNameKoFuzzy(name, country);
        }
        if (nameKo == null) {
            log.info("[KO_REFEREE_NAME_NEEDED] referee={}", refereeStr);
        }
        String displayName = nameKo != null ? nameKo : name;
        return (country == null || country.isBlank()) ? displayName : displayName + " (" + country + ")";
    }

    // ──────────────────────────────────────────────
    // 선수 / 감독
    // ──────────────────────────────────────────────

    /**
     * fixture 응답에서 내려줄 표시 이름과 풀네임 fallback 쌍.
     * displayName은 name 계열 필드, longName은 nameKoLong 계열 필드에 사용한다.
     */
    public record ResolvedName(String displayName, String longName) {}

    /**
     * 선수 이름 fallback 우선순위.
     * [id=0 선수] players.csv 전체 이름이 유일하게 일치할 때만 한글화 시도.
     * 1. players.csv name_ko_short  → (ko_short, ko_long)
     * 2. players.csv name_short     → (csv short, ko_long)  + diff 로그
     * 3. PersonNameFormatter로 API name 약식 변환
     *    - 실제로 약식화가 일어나면 longName은 (ko_long → csv long → API name) 순으로 채움
     *    - 이미 "A. Gomes" 같은 형태라 변환이 안 일어나면 longName은 ko_long 그대로 (없으면 null)
     *
     * @param playerId 선수 ID. 0이면 여러 선수가 같은 값을 쓸 수 있어 전체 이름으로 확인한다.
     * @param apiName API에서 받은 표시 이름. ID가 없을 때의 검색 단서와 한글 이름이 없을 때의 표시값으로 사용한다.
     */
    public ResolvedName resolvePlayerName(long playerId, String apiName) {
        // id=0: 축약명으로 신원을 추정하지 않고 전체 이름 일치만 허용한다.
        if (playerId == 0) {
            // 0은 여러 미확인 선수에게 공통으로 들어오는 값이다. 이 값을 ID 색인의 키로 쓰면
            // 서로 다른 선수가 모두 같은 사람이 된다. 이름 색인이 유일한 후보를 보장할 때만
            // 한글 이름을 채우고, 결정할 수 없으면 API 이름을 표시용으로만 정리한다.
            String[] row = csvLoader.getPlayerRowByName(apiName);
            if (row != null) {
                String koShort = (row.length > 6) ? row[6].trim() : "";
                String koLong  = (row.length > 5) ? row[5].trim() : "";
                if (!koShort.isEmpty()) {
                    return new ResolvedName(koShort, koLong.isEmpty() ? null : koLong);
                }
                if (!koLong.isEmpty()) {
                    // ko_long만 있을 때: 표시 이름은 API 이름 포맷 유지, longName만 한글
                    String display = PersonNameFormatter.buildNameShortAbbrev(apiName, null, null, null);
                    return new ResolvedName(display, koLong);
                }
            }
            // CSV 매칭 실패 — API 이름 그대로 반환 (로그는 FixtureService.printMissedPlayerLog가 담당)
            String display = PersonNameFormatter.buildNameShortAbbrev(apiName, null, null, null);
            return new ResolvedName(display, wasShortened(apiName, display) ? blankToNull(apiName) : null);
        }

        String nameKo = csvLoader.getPlayerNameKo(playerId);
        String nameKoLong = csvLoader.getPlayerNameKoLong(playerId);
        if (nameKo != null) return new ResolvedName(nameKo, nameKoLong);

        String csvShort = csvLoader.getPlayerNameShort(playerId);
        if (csvShort != null) {
            logShortNameDiffOnce("player", playerId, apiName, csvShort);
            // 한글 번역이 아직 없으면 CSV 영문 풀네임(name_long)으로라도 채운다.
            String longFallback = nameKoLong != null ? nameKoLong : csvLoader.getPlayerNameLong(playerId);
            return new ResolvedName(csvShort, longFallback);
        }

        String nationality = csvLoader.getPlayerNationality(playerId);
        String displayName = PersonNameFormatter.buildNameShortAbbrev(apiName, null, null, nationality);
        String longName = nameKoLong;
        if (longName == null && wasShortened(apiName, displayName)) {
            longName = firstNonBlank(csvLoader.getPlayerNameLong(playerId), blankToNull(apiName));
        }
        return new ResolvedName(displayName, longName);
    }

    /**
     * 경기 하나(양 팀 선발+교체)에 실제로 등장하는 player_id 목록을 받아, 이 경기 안에서는
     * 동명이인 충돌이 없어서 name_ko_short 이니셜을 1글자로 줄여도 되는 선수의 축약 표시
     * 이름을 계산한다. 예: CSV엔 "Ju. 벨링엄"(주드)/"Jo. 벨링엄"(조브) 둘 다 등록돼 있어도,
     * 이번 경기에 주드만 뛰면 "J. 벨링엄"으로 줄여서 반환한다.
     *
     * csvLoader.hasKoShortInitialCollision()로 "애초에 동명이인 대비용으로 확장된 이니셜"만
     * 대상으로 하므로, Kh./Dž./Ng.처럼 음절 특성상 여러 글자를 쓰는 이니셜은 이 경기에 그
     * 성을 쓰는 선수가 혼자뿐이어도 절대 줄이지 않는다(항상 원본 name_ko_short 유지).
     *
     * 반환된 Map에 없는 player_id는 원래 이름(csvLoader.getPlayerNameKo 그대로)을 쓰면 된다.
     * id=0(라인업 응답에 실제 id가 안 온 선수)은 대상에서 제외 — 별도의 이름 기반 매칭 경로를 탄다.
     *
     * @param fixturePlayerIds 양 팀 선발과 벤치에 표시할 선수 ID를 중복 없이 모은 값. 같은 ID를 두 번 넘기면
     *     같은 선수를 동명이인 두 명으로 셀 수 있다. 0과 null은 검사에서 제외한다.
     */
    public Map<Long, String> computeInitialShrinkOverrides(Collection<Long> fixturePlayerIds) {
        // 여기서의 모집단은 CSV 전체가 아니라 FixtureService.lineupInitials가 모은 선수다.
        // CSV에서 Ju. 벨링엄과 J. 벨링엄이 같은 키로 분류됐다고 가정한다.
        //   Ju.만 선발에 있고 J.가 명단에 없다면 Ju.를 J.로 줄여도 구별에 문제가 없다.
        //   상대 팀 벤치라도 J.가 있으면 줄인 결과가 겹치므로 원래 표기를 유지한다.
        //   CSV에서부터 같은 키를 가진 다른 선수가 없는 Kh. 같은 표기는 축약 대상에서 제외한다.
        // 이 때문에 첫 순회에서는 한 글자 이니셜도 그룹에 넣고 두 번째 순회에서만 건너뛴다.
        Map<String, List<Long>> groups = new HashMap<>();
        Map<Long, String[]> parsedByPlayer = new HashMap<>();

        for (Long playerId : fixturePlayerIds) {
            if (playerId == null || playerId == 0L) continue;
            String[] parsed = KoreanInitialUtil.splitLeadingInitial(csvLoader.getPlayerNameKo(playerId));
            if (parsed == null) continue;
            parsedByPlayer.put(playerId, parsed);
            String key = KoreanInitialUtil.reducedKey(parsed[0], parsed[1]);
            groups.computeIfAbsent(key, k -> new ArrayList<>()).add(playerId);
        }

        Map<Long, String> overrides = new HashMap<>();
        for (Map.Entry<Long, String[]> entry : parsedByPlayer.entrySet()) {
            long playerId = entry.getKey();
            String[] parsed = entry.getValue();
            if (parsed[0].length() <= 1) continue;                          // 이미 1글자
            if (!csvLoader.hasKoShortInitialCollision(playerId)) continue;  // 음절 특성상의 표기 — 보존

            String key = KoreanInitialUtil.reducedKey(parsed[0], parsed[1]);
            List<Long> group = groups.get(key);
            if (group != null && group.size() > 1) continue; // 이 경기 안에서도 실제 동명이인 충돌 존재 — 유지

            // 바뀌는 선수만 맵에 담는다. 호출자가 원래 이름과 합쳐 쓰므로 한글 전체 이름과
            // CSV 원본은 그대로 남고 다른 경기의 표시 규칙에도 영향을 주지 않는다.
            overrides.put(playerId, parsed[0].substring(0, 1) + ". " + parsed[1]);
        }
        return overrides;
    }

    /**
     * 감독 이름 fallback 우선순위. 선수와 동일한 규칙을 coaches.csv 기준으로 적용.
     * [id=0 또는 id 미제공 감독, 혹은 id는 왔지만 coaches.csv에 없는 감독] name_short/name_long
     * 이름 역매칭으로 한글화 시도. (API가 coach_id를 내려줬는데 CSV엔 그 id가 없는 경우도
     * id=0과 동일하게 취급 — 오타/미등록 id로 인해 ID 조회만으로는 못 찾는 경우 대응)
     *
     * @param coachId 감독 ID. 0이거나 CSV에 등록되지 않았으면 원문 이름으로 다시 찾는다.
     * @param apiName API가 제공한 감독 이름. 이름 조회와 표기 보완에 사용한다.
     */
    public ResolvedName resolveCoachName(long coachId, String apiName) {
        // 감독은 양수 ID가 있어도 CSV에 그 ID가 없으면 이름으로 다시 찾는다.
        // 이미 등록된 ID라면 이름의 철자가 달라도 ID를 우선한다. 미등록 감독을 찾는 경로와
        // 등록된 감독의 빈 한글 칸을 보충하는 경로를 구분해야 동명이인으로 바뀌지 않는다.
        if (coachId == 0 || !csvLoader.hasCoachId(coachId)) {
            String[] row = csvLoader.getCoachRowByName(apiName);
            if (row != null) {
                String koShort = (row.length > 5) ? row[5].trim() : "";
                String koLong  = (row.length > 4) ? row[4].trim() : "";
                if (!koShort.isEmpty()) {
                    return new ResolvedName(koShort, koLong.isEmpty() ? null : koLong);
                }
                if (!koLong.isEmpty()) {
                    // ko_long만 있을 때: 표시 이름은 API 이름 포맷 유지, longName만 한글
                    String display = PersonNameFormatter.buildNameShortAbbrev(apiName, null, null, null);
                    return new ResolvedName(display, koLong);
                }
            }
            // CSV 매칭 실패 — API 이름 그대로 반환
            String display = PersonNameFormatter.buildNameShortAbbrev(apiName, null, null, null);
            return new ResolvedName(display, null);
        }

        String nameKo = csvLoader.getCoachNameKo(coachId);
        String nameKoLong = csvLoader.getCoachNameKoLong(coachId);
        if (nameKo != null) return new ResolvedName(nameKo, nameKoLong);

        String csvShort = csvLoader.getCoachNameShort(coachId);
        if (csvShort != null) {
            logShortNameDiffOnce("coach", coachId, apiName, csvShort);
            // 한글 번역이 아직 없으면 CSV 영문 풀네임(name_long)으로라도 채운다.
            String longFallback = nameKoLong != null ? nameKoLong : csvLoader.getCoachNameLong(coachId);
            return new ResolvedName(csvShort, longFallback);
        }

        String nationality = csvLoader.getCoachNationality(coachId);
        String displayName = PersonNameFormatter.buildNameShortAbbrev(apiName, null, null, nationality);
        String longName = nameKoLong;
        if (longName == null && wasShortened(apiName, displayName)) {
            longName = firstNonBlank(csvLoader.getCoachNameLong(coachId), blankToNull(apiName));
        }
        return new ResolvedName(displayName, longName);
    }

    /**
     * 표시 이름만 필요한 호출자(PlayerService 등)를 위한 위임.
     */
    public String resolvePlayerDisplayName(long playerId, String apiName) {
        return resolvePlayerName(playerId, apiName).displayName();
    }

    public String resolveCoachDisplayName(long coachId, String apiName) {
        return resolveCoachName(coachId, apiName).displayName();
    }

    // ──────────────────────────────────────────────
    // 공통
    // ──────────────────────────────────────────────

    /**
     * formatter가 원본 API 이름을 실제로 줄였을 때만 true.
     */
    private static boolean wasShortened(String original, String resolved) {
        if (original == null || original.isBlank() || resolved == null || resolved.isBlank()) return false;
        return !original.trim().equals(resolved.trim());
    }

    private static String blankToNull(String value) {
        if (value == null) return null;
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static String firstNonBlank(String... values) {
        for (String v : values) {
            if (v != null && !v.isBlank()) return v.trim();
        }
        return null;
    }

    /**
     * CSV 값과 API 값이 다를 때 diff 로그를 앱 실행 중 1회만 출력.
     */
    public void logShortNameDiffOnce(String type, long id, String apiName, String csvShort) {
        if (apiName == null || apiName.isBlank() || csvShort == null || csvShort.isBlank()) return;
        String apiTrimmed = apiName.trim();
        String csvTrimmed = csvShort.trim();
        if (apiTrimmed.equals(csvTrimmed)) return;
        String key = type + "|" + id + "|" + apiTrimmed + "|" + csvTrimmed;
        if (loggedShortNameDiffs.add(key)) {
            log.info("[CSV_SHORT_NAME_DIFF] type={}, id={}, api={}, csv={}", type, id, apiTrimmed, csvTrimmed);
        }
    }
}
