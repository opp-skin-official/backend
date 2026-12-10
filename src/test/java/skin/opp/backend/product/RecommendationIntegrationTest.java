package skin.opp.backend.product;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.oauth2Login;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.oauth2.core.user.DefaultOAuth2User;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import skin.opp.backend.auth.KakaoOAuth2UserService;
import skin.opp.backend.TestUsers;
import skin.opp.backend.user.TermsService;
import skin.opp.backend.user.UserService;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** 맞춤 추천: 피부 유형·리포트 성분·주의 성분이 순서와 점수에 반영되는지. Docker 없으면 건너뜀. */
@SpringBootTest(properties = "spring.docker.compose.enabled=false")
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Testcontainers(disabledWithoutDocker = true)
class RecommendationIntegrationTest {

    @Container
    @ServiceConnection
    static PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:17");

    @Autowired MockMvc mvc;
    @Autowired UserService userService;
    @Autowired TermsService terms;
    @Autowired JdbcClient jdbc;
    @Autowired ObjectMapper json;

    private long userId;
    private long soothing, plain, harsh, inactive;

    @BeforeEach
    void setUp() {
        jdbc.sql("DELETE FROM user_products").update();
        jdbc.sql("DELETE FROM product_ingredients").update();
        jdbc.sql("DELETE FROM products").update();
        userId = TestUsers.member(userService, terms, "추천 사용자");
        soothing = product("진정 크림", true, "판테놀:Panthenol", "병풀추출물:Centella Asiatica Extract", "정제수:Water");
        plain = product("기본 로션", true, "정제수:Water", "글리세린:Glycerin");
        harsh = product("향 토너", true, "향료:Parfum", "변성알코올:Alcohol Denat.", "정제수:Water");
        inactive = product("판매 중지", false, "판테놀:Panthenol");
    }

    private RequestPostProcessor login(long id) {
        return oauth2Login().oauth2User(new DefaultOAuth2User(
                AuthorityUtils.createAuthorityList("ROLE_USER"),
                Map.of(KakaoOAuth2UserService.USER_ID, id), KakaoOAuth2UserService.USER_ID));
    }

    /** "한글:INCI" 순서대로 주요 성분을 넣는다. */
    private long product(String name, boolean active, String... ingredients) {
        long id = jdbc.sql("""
                INSERT INTO products (brand, name, category, price, active) VALUES ('테스트', :n, 'CREAM', 10000, :a) RETURNING id
                """).param("n", name).param("a", active).query(Long.class).single();
        for (int i = 0; i < ingredients.length; i++) {
            String[] kv = ingredients[i].split(":", 2);
            jdbc.sql("INSERT INTO product_ingredients (product_id, sort_order, name_ko, inci) VALUES (:p, :o, :k, :i)")
                    .param("p", id).param("o", i + 1).param("k", kv[0]).param("i", kv[1]).update();
        }
        return id;
    }

    private void skinType(String surveyCode) {
        jdbc.sql("""
                INSERT INTO skin_type_assessments (user_id, question_version, answers, axis_results, survey_code,
                    result_type_code, environment_tags)
                VALUES (:u, 1, '{}', '{}', :code, 'TYPE_08', '{}')
                """).param("u", userId).param("code", surveyCode).update();
    }

    /** 상담 리포트 하나 (analysis.ingredient_profile만 채움) */
    private long report(String recommendedInci, String cautionKey) {
        long c = jdbc.sql("""
                INSERT INTO conversations (user_id, kind, title, state) VALUES (:u, 'CONSULT', '테스트 상담', 'COMPLETED') RETURNING id
                """).param("u", userId).query(Long.class).single();
        jdbc.sql("INSERT INTO consultation_summaries (conversation_id, answers, red_flag) VALUES (:c, '{}', false)")
                .param("c", c).update();
        String analysis = """
                {"ingredient_profile":{"recommended_ingredients":[{"key":"x","inci":"%s","label_ko":"추천","score":0.9}],
                 "caution_ingredients":[{"key":"%s","label_ko":"주의"}]}}""".formatted(recommendedInci, cautionKey);
        jdbc.sql("INSERT INTO care_reports (conversation_id, user_id, analysis) VALUES (:c, :u, CAST(:a AS jsonb))")
                .param("c", c).param("u", userId).param("a", analysis).update();
        return c;
    }

    private JsonNode recommendations(String query) throws Exception {
        return json.readTree(mvc.perform(get("/api/products/recommendations" + query).with(login(userId)))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
    }

    @Test
    void requiresLogin() throws Exception {
        mvc.perform(get("/api/products/recommendations")).andExpect(status().isUnauthorized());
    }

    @Test
    void withoutSkinTypeNoScoresButActiveProductsListed() throws Exception {
        JsonNode body = recommendations("");

        assertThat(body.path("hasSkinType").asBoolean()).isFalse();
        assertThat(body.path("usedReport").asBoolean()).isFalse();
        assertThat(body.path("items").size()).isEqualTo(3);
        assertThat(body.path("items").get(0).path("score").isNull()).isTrue();
        assertThat(body.toString()).doesNotContain("판매 중지");
    }

    @Test
    void skinTypeAndReportOrderProductsWithReasonsAndLeaveOutReportCautions() throws Exception {
        skinType("OSNT-L");
        report("Centella Asiatica Extract", "synthetic_fragrance");

        JsonNode items = recommendations("").path("items");

        // 향 토너(향료)는 리포트가 피하라고 한 성분이 있어 추천에서 빠진다.
        assertThat(items).extracting(i -> i.path("product").path("id").asLong()).containsExactly(soothing, plain);
        // 50 + 30·1(판테놀·병풀 도움) + 20·cos([1, 0.63, 0.5]·[0, 0.9, 0]) = 50 + 30 + 9.8 → 90
        assertThat(items.get(0).path("score").asInt()).isEqualTo(90);
        assertThat(items.get(1).path("score").asInt()).isEqualTo(50);
        assertThat(items.get(0).path("reasons").toString()).contains("판테놀: 진정과 보습", "리포트 추천 성분 추천");

        // 제품 목록에서는 그대로 보이고 점수만 낮다.
        mvc.perform(get("/api/products?sort=RECOMMENDED").with(login(userId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[?(@.id == %d)].matchScore".formatted(harsh)).value(org.hamcrest.Matchers.contains(
                        org.hamcrest.Matchers.lessThan(50))));
    }

    @Test
    void registeredAlertLeavesProductOut() throws Exception {
        skinType("OSNT-L");
        jdbc.sql("INSERT INTO skin_alerts (user_id, target) VALUES (:u, '판테놀')").param("u", userId).update();

        JsonNode items = recommendations("").path("items");

        assertThat(items).extracting(i -> i.path("product").path("id").asLong()).doesNotContain(soothing);
        assertThat(items.get(0).path("product").path("id").asLong()).isEqualTo(plain);
    }

    @Test
    void consultationIdUsesThatReportAndChecksOwner() throws Exception {
        skinType("OSNT-L");
        long first = report("Glycerin", "none");
        report("Centella Asiatica Extract", "none"); // 더 최근 리포트

        JsonNode withFirst = recommendations("?consultationId=" + first + "&limit=1");
        assertThat(withFirst.path("usedReport").asBoolean()).isTrue();
        assertThat(withFirst.path("items").size()).isEqualTo(1);
        assertThat(withFirst.path("items").get(0).path("reasons").toString()).doesNotContain("리포트 추천 성분 추천\"]");

        long other = TestUsers.member(userService, terms, "다른 사용자");
        mvc.perform(get("/api/products/recommendations?consultationId=" + first).with(login(other)))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.detail").value("상담 리포트를 찾을 수 없어요."));
        assertThat(inactive).isPositive();
    }

    private JsonNode list(String query) throws Exception {
        return json.readTree(mvc.perform(get("/api/products" + query).with(login(userId)))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString()).path("items");
    }

    @Test
    void recommendedSortUsesMatchScoreWhenSkinTypeExists() throws Exception {
        // 스킨 유형 없음: 기존처럼 최신 등록순, 점수 없음
        JsonNode before = list("?sort=RECOMMENDED");
        assertThat(before.get(0).path("id").asLong()).isEqualTo(harsh);
        assertThat(before.get(0).path("matchScore").isNull()).isTrue();

        skinType("OSNT-L");
        JsonNode after = list("?sort=RECOMMENDED");
        assertThat(after).extracting(n -> n.path("id").asLong()).containsExactly(soothing, plain, harsh);
        assertThat(after.get(0).path("matchScore").asInt()).isEqualTo(80);
        assertThat(after.get(2).path("matchScore").asInt()).isEqualTo(35);
    }

    @Test
    void priceSortKeepsOrderButShowsScores() throws Exception {
        skinType("OSNT-L");
        jdbc.sql("UPDATE products SET price = 30000 WHERE id = :id").param("id", soothing).update();

        JsonNode items = list("?sort=PRICE_DESC");

        assertThat(items.get(0).path("id").asLong()).isEqualTo(soothing);
        assertThat(items).allSatisfy(n -> assertThat(n.path("matchScore").isNumber()).isTrue());
    }

    @Test
    void recommendedSortRespectsFiltersAndPages() throws Exception {
        skinType("OSNT-L");
        jdbc.sql("UPDATE products SET category = 'TONER' WHERE id = :id").param("id", harsh).update();
        for (int i = 0; i < 21; i++) product("추가 " + i, true, "정제수:Water");

        JsonNode toners = list("?sort=RECOMMENDED&category=TONER");
        assertThat(toners).extracting(n -> n.path("id").asLong()).containsExactly(harsh);

        JsonNode page0 = json.readTree(mvc.perform(get("/api/products?sort=RECOMMENDED&page=0").with(login(userId)))
                .andReturn().getResponse().getContentAsString());
        JsonNode page1 = json.readTree(mvc.perform(get("/api/products?sort=RECOMMENDED&page=1").with(login(userId)))
                .andReturn().getResponse().getContentAsString());
        assertThat(page0.path("items").size()).isEqualTo(20);
        assertThat(page0.path("hasNext").asBoolean()).isTrue();
        assertThat(page0.path("items").get(0).path("id").asLong()).isEqualTo(soothing);
        assertThat(page1.path("items").size()).isEqualTo(4); // 3 + 21 = 24개
        assertThat(page1.path("hasNext").asBoolean()).isFalse();
        assertThat(page1.path("items").get(page1.path("items").size() - 1).path("id").asLong()).isEqualTo(harsh);
    }

    @Test
    void detailKeyIngredientsAreCappedPerGroupAndSplitByFit() throws Exception {
        skinType("OSNT");
        String[] many = new String[30];
        for (int i = 0; i < many.length; i++) many[i] = "성분" + i + ":Filler " + i;
        many[10] = "판테놀:Panthenol";
        many[20] = "향료:Parfum";
        long id = product("긴 성분 제품", true, many);

        JsonNode items = json.readTree(mvc.perform(get("/api/products/" + id).with(login(userId)))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString()).path("keyIngredients");

        assertThat(items).hasSize(10); // 주의 1 + 도움 1 + 그 외 최대 8
        // 잘 안 맞는 → 잘 맞는 → 나머지(앞쪽 성분) 순
        assertThat(items.get(0).path("fit").asText()).isEqualTo("CAUTION");
        assertThat(items.get(0).path("inci").asText()).isEqualTo("Parfum");
        assertThat(items.get(1).path("fit").asText()).isEqualTo("GOOD");
        assertThat(items.get(1).path("inci").asText()).isEqualTo("Panthenol");
        assertThat(items.get(2).path("fit").asText()).isEqualTo("NEUTRAL");
        assertThat(items.get(2).path("inci").asText()).isEqualTo("Filler 0");
        assertThat(items.get(9).path("inci").asText()).isEqualTo("Filler 7");
    }

    @Test
    void detailFullIngredientsFallBackToAllRegisteredIngredients() throws Exception {
        long id = product("전성분 없는 제품", true, "정제수:Water", "글리세린:Glycerin", "판테놀:Panthenol");

        mvc.perform(get("/api/products/" + id).with(login(userId)))
                .andExpect(jsonPath("$.fullIngredients").value("정제수, 글리세린, 판테놀"));
    }
}
