package com.commerceai.product;

import com.jayway.jsonpath.JsonPath;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

import static com.commerceai.security.SecurityFixtures.merchant;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.hasItems;
import static org.hamcrest.Matchers.not;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@EnabledIfEnvironmentVariable(named = "XINGHE_TEST_DB_PASSWORD", matches = ".+")
@ActiveProfiles("demo")
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:mysql://${XINGHE_TEST_DB_HOST:127.0.0.1}:${XINGHE_TEST_DB_PORT:3307}/xinghe_mall_test"
                + "?connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true",
        "spring.datasource.username=xinghe_test",
        "spring.datasource.password=${XINGHE_TEST_DB_PASSWORD}"
})
@AutoConfigureMockMvc
@Transactional
class MerchantProductMySqlTest {
    private static final String PRODUCTS = "/api/merchant/products";
    private static final String PAGE = PRODUCTS + "/page";
    private static final String DETAIL = PRODUCTS + "/{id}";
    private static final String COVER = DETAIL + "/cover";
    private static final String OUT_OF_STOCK = PRODUCTS + "/out-of-stock";
    private static final String PUBLIC_DETAIL = "/api/shops/a/products/{id}";
    private static final String PUBLIC_LIST = "/api/shops/a/products";
    private static final String PUBLICATION = DETAIL + "/publication";
    private static final String BATCH = PRODUCTS + "/publication/batch";
    private static final String VERSION = "X-Product-Version";
    private static final String PNG = "data:image/png;base64,"
            + "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAIAAACQd1PeAAAADElEQVR4nGPQCN8NAAHlATsYVVpQAAAAAElFTkSuQmCC";
    private static final Instant FIXTURE_TIME = Instant.parse("2025-05-02T03:04:05.123456Z");

    @Autowired
    private MockMvc mvc;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private ProductService products;

    @Test
    void findsAnExactShopNumberAndKeepsItAcrossEditsAndPublication() throws Exception {
        long first = jdbc.queryForObject("SELECT COALESCE(MAX(next_product_no), 1) FROM product_number_sequence", Long.class);
        for (String tenant : List.of("a", "b")) {
            jdbc.update("""
                    INSERT INTO product_number_sequence (tenant_id, next_product_no) VALUES (?, ?)
                    ON DUPLICATE KEY UPDATE next_product_no = ?
                    """, tenant, first, first);
        }
        String fixture = fixturePrefix();
        String firstId = insert("a", fixture, 1, true);
        insert("b", fixture, 1, true);
        String secondId = insert("a", fixture + " " + first, 2, true);

        assertOnlySearchMatch(Long.toString(first), firstId);
        mvc.perform(get(PAGE).with(merchant("a")).param("q", fixture).param("sort", "productNoAsc"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items[*].id", contains(firstId, secondId)));
        mvc.perform(get(PAGE).with(merchant("a")).param("q", fixture).param("sort", "productNoDesc"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items[*].id", contains(secondId, firstId)));
        mvc.perform(get(DETAIL, firstId).with(merchant("a")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.productNo").value((int) first));

        mvc.perform(put(DETAIL, firstId).with(merchant("a")).with(csrf().asHeader())
                        .header(VERSION, version("a", firstId)).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"改名后\",\"price\":\"39.90\",\"stock\":1,\"published\":true}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.productNo").value((int) first));
        mvc.perform(get(PUBLIC_DETAIL, firstId)).andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(firstId)).andExpect(jsonPath("$.productNo").doesNotExist());
        mvc.perform(put(PUBLICATION, firstId).with(merchant("a")).with(csrf().asHeader())
                        .header(VERSION, version("a", firstId)).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"published\":false}"))
                .andExpect(status().isNoContent());
        assertOnlySearchMatch(Long.toString(first), firstId);
    }

    @Test
    void paginatesWholeStoreWithStableTiesAndCountsIndependentOfSelectedStatus() throws Exception {
        String fixture = fixturePrefix();
        List<String> ids = new ArrayList<>();
        for (int index = 0; index < 54; index++) {
            String id = insert("a", fixture + " Catalog " + index, index % 3 == 0 ? 0 : 12, index % 2 == 0);
            ids.add(id);
        }
        insert("b", fixture + " Catalog other store", 0, true);

        List<String> actual = new ArrayList<>();
        for (int page = 1; page <= 3; page++) {
            MvcResult result = mvc.perform(get(PAGE).with(merchant("a"))
                            .param("q", "  " + fixture.toLowerCase(Locale.ROOT) + "  ")
                            .param("page", String.valueOf(page)))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.page").value(page))
                    .andExpect(jsonPath("$.pageSize").value(20))
                    .andExpect(jsonPath("$.total").value(54))
                    .andExpect(jsonPath("$.counts.all").value(54))
                    .andExpect(jsonPath("$.counts.published").value(27))
                    .andExpect(jsonPath("$.counts.unpublished").value(27))
                    .andReturn();
            actual.addAll(JsonPath.<List<String>>read(json(result), "$.items[*].id"));
        }
        assertThat(actual).containsExactlyElementsOf(ids.stream().sorted().toList());

        mvc.perform(get(PAGE).with(merchant("a"))
                        .param("q", fixture).param("status", "unpublished").param("stock", "out")
                        .param("sort", "stockAsc").param("page", "50").param("pageSize", "50"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.page").value(1))
                .andExpect(jsonPath("$.pageSize").value(50))
                .andExpect(jsonPath("$.total").value(9))
                .andExpect(jsonPath("$.counts.all").value(18))
                .andExpect(jsonPath("$.counts.published").value(9))
                .andExpect(jsonPath("$.counts.unpublished").value(9))
                .andExpect(jsonPath("$.items.length()").value(9))
                .andExpect(jsonPath("$.items[0].stock").value(0))
                .andExpect(jsonPath("$.items[0].published").value(false));

        mvc.perform(get(PAGE).with(merchant("b")).param("q", fixture))
                .andExpect(status().isOk()).andExpect(jsonPath("$.total").value(1))
                .andExpect(jsonPath("$.counts.published").value(1));
        mvc.perform(get(PAGE).with(merchant("a")).param("sort", "name"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void searchesLiteralWildcardsWithAsciiCaseFoldingAndFullIdMatching() throws Exception {
        String fixture = fixturePrefix();
        String literal = insert("a", fixture + "-%_Visible", 5, true);
        insert("a", fixture + "-ABVisible", 5, true);
        String ascii = insert("a", fixture + "-K mark", 5, true);
        insert("a", fixture + "-K mark", 5, true);

        assertOnlySearchMatch(fixture + "-%_visible", literal);
        assertOnlySearchMatch(fixture + "-k mark", ascii);
        assertOnlySearchMatch(literal.toUpperCase(Locale.ROOT), literal);
        mvc.perform(get(PAGE).with(merchant("a")).param("q", literal.substring(0, 18)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.total").value(0));
    }

    @Test
    void protectsDraftAndCoverAndPreservesThePublicStockAndPublicationRules() throws Exception {
        var response = mvc.perform(post(PRODUCTS).with(merchant("a")).with(csrf().asHeader())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"name":"  联调封面草稿  ","price":"39.90","stock":12,
                                 "published":false,"imageUrl":"%s","description":"封面说明"}
                                """.formatted(PNG)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.name").value("联调封面草稿"))
                .andExpect(jsonPath("$.priceCents").value(3990))
                .andReturn();
        String id = JsonPath.read(json(response), "$.id");
        assertThat(jdbc.queryForMap("SELECT price_cents, stock, published FROM product WHERE id = ?", id))
                .containsEntry("price_cents", 3990).containsEntry("stock", 12).containsEntry("published", false);

        mvc.perform(get(DETAIL, id)).andExpect(status().isUnauthorized());
        mvc.perform(get(DETAIL, id).with(merchant("b"))).andExpect(status().isNotFound());
        mvc.perform(get(PAGE).with(merchant("b")).header("X-Expected-Tenant", "a"))
                .andExpect(status().isUnauthorized());
        mvc.perform(post(PRODUCTS).with(merchant("b")).with(csrf().asHeader())
                        .header("X-Expected-Tenant", "a").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"会话已切换\",\"price\":\"1.00\",\"stock\":0,\"published\":false}"))
                .andExpect(status().isUnauthorized());
        mvc.perform(get(COVER, id).with(merchant("b"))).andExpect(status().isNotFound());
        mvc.perform(get(DETAIL, id).with(merchant("a")).header("X-Expected-Tenant", "a"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.imageUrl").value(PNG))
                .andExpect(jsonPath("$.description").value("封面说明"));
        mvc.perform(get(PAGE).with(merchant("a")).param("q", id))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items[0].imageUrl").doesNotExist())
                .andExpect(jsonPath("$.items[0].description").doesNotExist())
                .andExpect(jsonPath("$.items[0].coverUrl").value(PRODUCTS + "/" + id + "/cover"));
        mvc.perform(get(COVER, id).with(merchant("a")))
                .andExpect(status().isOk()).andExpect(content().contentType(MediaType.IMAGE_PNG));
        mvc.perform(get(PUBLIC_DETAIL, id)).andExpect(status().isNotFound());

        String draftVersion = version("a", id);
        String edit = "{\"name\":\"联调封面草稿\",\"price\":\"39.90\",\"stock\":0,\"published\":true}";
        mvc.perform(put(DETAIL, id).with(merchant("a")).with(csrf().asHeader()).header(VERSION, draftVersion)
                        .contentType(MediaType.APPLICATION_JSON).content(edit))
                .andExpect(status().isOk()).andExpect(jsonPath("$.published").value(true));
        mvc.perform(get(PUBLIC_DETAIL, id)).andExpect(status().isOk()).andExpect(jsonPath("$.stock").value(0));
        mvc.perform(get(PUBLIC_LIST)).andExpect(jsonPath("$.products[*].id", hasItems(id)));
        mvc.perform(put(PUBLICATION, id).with(merchant("a")).with(csrf().asHeader()).header(VERSION, version("a", id))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"published\":false}"))
                .andExpect(status().isNoContent());
        mvc.perform(get(PUBLIC_DETAIL, id)).andExpect(status().isNotFound());
        mvc.perform(get(PUBLIC_LIST)).andExpect(jsonPath("$.products[*].id", not(hasItems(id))));
        mvc.perform(get(DETAIL, id).with(merchant("a")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.published").value(false));
    }

    @Test
    void rejectsOldEditAndPublicationVersionsAfterACompetingChange() throws Exception {
        String id = insert("a", fixturePrefix(), 12, false);
        String original = version("a", id);
        String newStock = "{\"name\":\"其他会话\",\"price\":\"39.90\",\"stock\":18,\"published\":true}";
        String oldStock = "{\"name\":\"过期数据\",\"price\":\"39.90\",\"stock\":12,\"published\":false}";
        mvc.perform(put(DETAIL, id).with(merchant("a")).with(csrf().asHeader()).header(VERSION, original)
                        .contentType(MediaType.APPLICATION_JSON).content(newStock))
                .andExpect(status().isOk());
        String current = version("a", id);
        assertThat(Instant.parse(current)).isAfter(Instant.parse(original));
        mvc.perform(put(DETAIL, id).with(merchant("a")).with(csrf().asHeader()).header(VERSION, original)
                        .contentType(MediaType.APPLICATION_JSON).content(oldStock))
                .andExpect(status().isConflict());
        mvc.perform(put(PUBLICATION, id).with(merchant("a")).with(csrf().asHeader()).header(VERSION, original)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"published\":false}"))
                .andExpect(status().isConflict());
        mvc.perform(put(DETAIL, id).with(merchant("b")).with(csrf().asHeader()).header(VERSION, current)
                        .contentType(MediaType.APPLICATION_JSON).content(oldStock))
                .andExpect(status().isNotFound());
        assertThat(jdbc.queryForMap("SELECT stock, published FROM product WHERE id = ?", id))
                .containsEntry("stock", 18).containsEntry("published", true);
    }

    @Test
    void processesOnlyEligibleSnapshotItemsAndReportsBatchResultsInRequestOrder() throws Exception {
        String prefix = fixturePrefix();
        String restocked = insert("a", prefix + "补货", 0, true);
        String eligible = insert("a", prefix + "缺货", 0, true);
        String conflict = insert("a", prefix + "并发", 0, true);
        String already = insert("a", prefix + "已下架", 0, false);
        String other = insert("b", prefix + "其他店铺", 0, true);
        mvc.perform(get(OUT_OF_STOCK).with(merchant("a")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[*].id", hasItems(restocked, eligible, conflict)))
                .andExpect(jsonPath("$[*].id", not(hasItems(other))))
                .andExpect(jsonPath("$[*].id", not(hasItems(already))));
        String body = """
                {"published":false,"onlyOutOfStock":true,"items":[%s,%s,%s,%s,%s]}
                """.formatted(item(restocked, version("a", restocked)), item(eligible, version("a", eligible)),
                item(conflict, version("a", conflict)), item(already, version("a", already)), item(other, version("b", other)));

        mvc.perform(post(BATCH).with(merchant("a")).contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isForbidden());
        assertThat(published(eligible)).isTrue();
        jdbc.update("UPDATE product SET stock = 9, updated_at = DATE_ADD(updated_at, INTERVAL 1 MICROSECOND) WHERE id = ?", restocked);
        jdbc.update("UPDATE product SET description = ?, updated_at = DATE_ADD(updated_at, INTERVAL 1 MICROSECOND) WHERE id = ?",
                "并发修改", conflict);

        mvc.perform(post(BATCH).with(merchant("a")).with(csrf().asHeader())
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[*].id", contains(restocked, eligible, conflict, already, other)))
                .andExpect(jsonPath("$.items[*].state", contains("skipped", "saved", "conflict", "skipped", "missing")));
        assertThat(published(restocked)).isTrue();
        assertThat(published(eligible)).isFalse();
        assertThat(published(conflict)).isTrue();
        assertThat(published(other)).isTrue();
        mvc.perform(get(PUBLIC_DETAIL, eligible)).andExpect(status().isNotFound());

        String retry = "{\"published\":false,\"onlyOutOfStock\":true,\"items\":[%s]}"
                .formatted(item(conflict, version("a", conflict)));
        mvc.perform(post(BATCH).with(merchant("a")).with(csrf().asHeader())
                        .contentType(MediaType.APPLICATION_JSON).content(retry))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items[0].state").value("saved"));
        assertThat(published(conflict)).isFalse();

        String stockVersion = version("a", restocked);
        String publishAgain = "{\"published\":true,\"items\":[%s,%s]}"
                .formatted(item(eligible, version("a", eligible)), item(restocked, stockVersion));
        mvc.perform(post(BATCH).with(merchant("a")).with(csrf().asHeader())
                        .contentType(MediaType.APPLICATION_JSON).content(publishAgain))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[*].state", contains("saved", "skipped")));
        mvc.perform(get(PUBLIC_DETAIL, eligible)).andExpect(status().isOk()).andExpect(jsonPath("$.stock").value(0));
        assertThat(version("a", restocked)).isEqualTo(stockVersion);
    }

    @Test
    void persistsVariantPhotosAndTotalsPreservingLegacyWrites() throws Exception {
        String fixture = fixturePrefix();
        String id = createVariantProduct("a", fixture, true);
        mvc.perform(get(DETAIL, id).with(merchant("a")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.priceCents").value(2000))
                .andExpect(jsonPath("$.stock").value(12))
                .andExpect(jsonPath("$.variants[*].name", contains("标准款", "加宽款")))
                .andExpect(jsonPath("$.variants[*].priceCents", contains(2000, 5000)))
                .andExpect(jsonPath("$.variants[*].stock", contains(12, 0)))
                .andExpect(jsonPath("$.variants[0].imageUrl").value(PNG));
        mvc.perform(get(DETAIL, id).with(merchant("b"))).andExpect(status().isNotFound());
        mvc.perform(get(PUBLIC_DETAIL, id)).andExpect(status().isOk())
                .andExpect(jsonPath("$.variants[1].priceCents").value(5000));
        mvc.perform(get(OUT_OF_STOCK).with(merchant("a")))
                .andExpect(status().isOk()).andExpect(jsonPath("$[*].id", not(hasItems(id))));

        String firstVersion = version("a", id);
        String legacy = "{\"name\":\"%s 改名\",\"price\":\"1.00\",\"stock\":0,\"published\":true}".formatted(fixture);
        mvc.perform(put(DETAIL, id).with(merchant("a")).with(csrf().asHeader())
                        .header(VERSION, firstVersion).contentType(MediaType.APPLICATION_JSON).content(legacy))
                .andExpect(status().isOk()).andExpect(jsonPath("$.stock").value(12));
        mvc.perform(put(DETAIL, id).with(merchant("a")).with(csrf().asHeader())
                        .header(VERSION, firstVersion).contentType(MediaType.APPLICATION_JSON).content(legacy))
                .andExpect(status().isConflict());
        mvc.perform(get(DETAIL, id).with(merchant("a")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.variants.length()").value(2));

        String single = "{\"name\":\"%s 单款\",\"price\":\"18.50\",\"stock\":3,\"published\":true,\"variants\":[]}".formatted(fixture);
        mvc.perform(put(DETAIL, id).with(merchant("a")).with(csrf().asHeader())
                        .header(VERSION, version("a", id)).contentType(MediaType.APPLICATION_JSON).content(single))
                .andExpect(status().isOk()).andExpect(jsonPath("$.priceCents").value(1850))
                .andExpect(jsonPath("$.stock").value(3));
        mvc.perform(get(DETAIL, id).with(merchant("a")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.variants.length()").value(0));
    }

    @Test
    void filtersRealVariantPricesAndSortsByNameAndPriceRangeExtremes() throws Exception {
        String fixture = fixturePrefix();
        String multi = createVariantProduct("a", fixture + " Z", true);
        String one = insert("a", fixture + " A", 5, false);
        createVariantProduct("b", fixture + " Other", true);

        mvc.perform(get(PAGE).with(merchant("a")).param("q", fixture).param("minPriceCents", "3000").param("maxPriceCents", "4000"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items[*].id", contains(one)))
                .andExpect(jsonPath("$.counts.all").value(1)).andExpect(jsonPath("$.counts.published").value(0));
        mvc.perform(get(PAGE).with(merchant("a")).param("q", fixture).param("minPriceCents", "5000").param("maxPriceCents", "5000"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items[*].id", contains(multi)))
                .andExpect(jsonPath("$.items[0].priceCents").value(2000))
                .andExpect(jsonPath("$.items[0].maxPriceCents").value(5000))
                .andExpect(jsonPath("$.items[0].variantCount").value(2))
                .andExpect(jsonPath("$.items[0].outOfStockVariantCount").value(1));
        mvc.perform(get(PAGE).with(merchant("a")).param("q", fixture).param("sort", "nameAsc"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items[*].id", contains(one, multi)));
        mvc.perform(get(PAGE).with(merchant("a")).param("q", fixture).param("sort", "priceAsc"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items[*].id", contains(multi, one)));
        mvc.perform(get(PAGE).with(merchant("a")).param("q", fixture).param("sort", "priceDesc"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items[*].id", contains(multi, one)));
        mvc.perform(get(PAGE).with(merchant("a")).param("minPriceCents", "5001").param("maxPriceCents", "5000"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void keepsVariantIdsWhenReorderedAndRejectsIdsFromAnotherShopBeforeWriting() throws Exception {
        String fixture = fixturePrefix();
        String productId = createVariantProduct("a", fixture, false);
        String foreignProductId = createVariantProduct("b", fixture + " Other", false);
        var original = mvc.perform(get(DETAIL, productId).with(merchant("a"))).andExpect(status().isOk()).andReturn();
        var foreign = mvc.perform(get(DETAIL, foreignProductId).with(merchant("b"))).andExpect(status().isOk()).andReturn();
        String firstId = JsonPath.read(json(original), "$.variants[0].id");
        String secondId = JsonPath.read(json(original), "$.variants[1].id");
        String foreignId = JsonPath.read(json(foreign), "$.variants[0].id");
        String reorder = """
                {"name":"%s","published":false,"variants":[
                    {"id":"%s","name":"加宽款","price":"35.50","stock":2},
                    {"id":"%s","name":"标准款","price":"20.00","stock":3}
                ]}
                """.formatted(fixture, secondId, firstId);
        mvc.perform(put(DETAIL, productId).with(merchant("a")).with(csrf().asHeader())
                        .header(VERSION, version("a", productId)).contentType(MediaType.APPLICATION_JSON).content(reorder))
                .andExpect(status().isOk()).andExpect(jsonPath("$.variants[*].id", contains(secondId, firstId)))
                .andExpect(jsonPath("$.priceCents").value(2000)).andExpect(jsonPath("$.stock").value(5));

        String currentVersion = version("a", productId);
        String invalid = """
                {"name":"非法改名","published":true,"variants":[
                    {"id":"%s","name":"其他店铺款式","price":"1.00","stock":99}
                ]}
                """.formatted(foreignId);
        mvc.perform(put(DETAIL, productId).with(merchant("a")).with(csrf().asHeader())
                        .header(VERSION, currentVersion).contentType(MediaType.APPLICATION_JSON).content(invalid))
                .andExpect(status().isBadRequest());
        mvc.perform(get(DETAIL, productId).with(merchant("a")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.name").value(fixture))
                .andExpect(jsonPath("$.version").value(currentVersion))
                .andExpect(jsonPath("$.stock").value(5)).andExpect(jsonPath("$.published").value(false))
                .andExpect(jsonPath("$.variants[*].id", contains(secondId, firstId)));
    }

    private String createVariantProduct(String tenant, String name, boolean published) throws Exception {
        String body = """
                {"name":"%s","price":"1.00","stock":1,"published":%s,"variants":[
                    {"name":"标准款","price":"20.00","stock":12,"imageUrl":"%s"},
                    {"name":"加宽款","price":"50.00","stock":0,"imageUrl":""}
                ]}
                """.formatted(name, published, PNG);
        MvcResult result = mvc.perform(post(PRODUCTS).with(merchant(tenant)).with(csrf().asHeader())
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isCreated()).andReturn();
        return JsonPath.read(json(result), "$.id");
    }

    @Test
    void publicCatalogIncludesPriceExtremesWithoutVariantDetails() throws Exception {
        String fixture = fixturePrefix();
        String multi = createVariantProduct("a", fixture + " 多款", true);
        String single = insert("a", fixture + " 单款", 4, true);
        String draft = createVariantProduct("a", fixture + " 草稿", false);
        String otherShop = createVariantProduct("b", fixture + " 其他店", true);
        String multiPath = "$.products[?(@.id == '%s')]".formatted(multi);
        String singlePath = "$.products[?(@.id == '%s')]".formatted(single);

        mvc.perform(get(PUBLIC_LIST))
                .andExpect(status().isOk())
                .andExpect(jsonPath(multiPath + ".priceCents", contains(2000)))
                .andExpect(jsonPath(multiPath + ".maxPriceCents", contains(5000)))
                .andExpect(jsonPath(multiPath + ".variants").isEmpty())
                .andExpect(jsonPath(singlePath + ".priceCents", contains(3990)))
                .andExpect(jsonPath(singlePath + ".maxPriceCents", contains(3990)))
                .andExpect(jsonPath("$.products[*].id", not(hasItems(draft))))
                .andExpect(jsonPath("$.products[*].id", not(hasItems(otherShop))));
    }

    private static String json(MvcResult result) throws Exception {
        return result.getResponse().getContentAsString(StandardCharsets.UTF_8);
    }

    private static String fixturePrefix() {
        return "Fixture" + UUID.randomUUID().toString().substring(0, 16);
    }

    private String insert(String tenant, String name, int stock, boolean published) {
        String id = products.create(tenant, new CreateProductRequest(
                name, new BigDecimal("39.90"), stock, published, "", "")).id();
        jdbc.update("UPDATE product SET updated_at = ? WHERE id = ?", Timestamp.from(FIXTURE_TIME), id);
        return id;
    }

    private void assertOnlySearchMatch(String query, String id) throws Exception {
        mvc.perform(get(PAGE).with(merchant("a")).param("q", query))
                .andExpect(status().isOk()).andExpect(jsonPath("$.total").value(1))
                .andExpect(jsonPath("$.items[0].id").value(id));
    }

    private String version(String tenant, String id) throws Exception {
        MvcResult result = mvc.perform(get(DETAIL, id).with(merchant(tenant)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.version").isString()).andReturn();
        return JsonPath.read(json(result), "$.version");
    }

    private static String item(String id, String version) {
        return "{\"id\":\"%s\",\"version\":\"%s\"}".formatted(id, version);
    }

    private boolean published(String id) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT published FROM product WHERE id = ?", Boolean.class, id));
    }
}
