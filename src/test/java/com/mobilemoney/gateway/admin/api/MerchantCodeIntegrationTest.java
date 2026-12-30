package com.mobilemoney.gateway.admin.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.ResultActions;

import com.mobilemoney.gateway.IntegrationTest;

/** Codes made from the merchant's name, and checking a typed one. */
class MerchantCodeIntegrationTest extends IntegrationTest {

    private final String word = "shop" + UUID.randomUUID().toString().substring(0, 8);

    private ResultActions create(String name, String code) throws Exception {
        return mvc.perform(post("/api/admin/merchants").with(admin()).contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"" + name + "\"" + (code == null ? "" : ",\"code\":\"" + code + "\"")
                        + ",\"contactEmail\":\"shop@example.com\",\"contactPhone\":\"0772123456\"}"));
    }

    private String createdCode(String name, String code) throws Exception {
        return parse(create(name, code).andExpect(status().isCreated()).andReturn().getResponse()
                .getContentAsString()).at("/merchant/code").asString();
    }

    @Test
    void theCodeComesFromTheNameAndGetsANumberWhenTaken() throws Exception {
        assertThat(createdCode("Kampala " + word + " Ltd", null)).isEqualTo("kampala-" + word);
        assertThat(createdCode("Kampala " + word, "")).isEqualTo("kampala-" + word + "-2");

        mvc.perform(get("/api/admin/merchants/code-suggestion").param("name", "Kampala " + word + " Limited")
                        .with(admin()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value("kampala-" + word + "-3"))
                .andExpect(jsonPath("$.similar.length()").value(2))
                .andExpect(jsonPath("$.similar[0].code").value("kampala-" + word))
                .andExpect(jsonPath("$.similar[0].name").value("Kampala " + word + " Ltd"));
    }

    @Test
    void aMerchantOfTheSameNameUnderAnotherCodeIsSimilar() throws Exception {
        createdCode("Nile " + word, "x-" + word);
        mvc.perform(get("/api/admin/merchants/code-suggestion").param("name", " nile " + word).with(admin()))
                .andExpect(jsonPath("$.code").value("nile-" + word))
                .andExpect(jsonPath("$.similar[0].code").value("x-" + word));
    }

    @Test
    void aTypedCodeIsKeptOrRefusedNeverChanged() throws Exception {
        assertThat(createdCode("Some shop", "My-" + word)).isEqualTo("my-" + word);
        create("Other shop", "my-" + word).andExpect(status().isConflict());

        check("MY-" + word).andExpect(jsonPath("$.valid").value(true)).andExpect(jsonPath("$.available").value(false))
                .andExpect(jsonPath("$.takenBy.name").value("Some shop"));
        check("free-" + word).andExpect(jsonPath("$.available").value(true));
        check("a b").andExpect(jsonPath("$.valid").value(false)).andExpect(jsonPath("$.available").value(false));
    }

    private ResultActions check(String code) throws Exception {
        return mvc.perform(get("/api/admin/merchants/code-check").param("code", code).with(admin()))
                .andExpect(status().isOk());
    }

    @Test
    void aNameWithoutLatinLettersGetsANumberedCode() throws Exception {
        assertThat(createdCode("\u5317\u4eac", null)).matches("merchant-1\\d{3}");
    }

    @Test
    void savingTheSameNameAtOnceGivesDifferentCodes() throws Exception {
        try (var threads = Executors.newFixedThreadPool(4)) {
            List<Callable<String>> saves = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                saves.add(() -> createdCode("Race " + word, null));
            }
            List<String> codes = new ArrayList<>();
            for (Future<String> f : threads.invokeAll(saves)) {
                codes.add(f.get());
            }
            assertThat(codes).containsExactlyInAnyOrder("race-" + word, "race-" + word + "-2", "race-" + word + "-3",
                    "race-" + word + "-4");
        }
    }

    @Test
    void onlyAdmins() throws Exception {
        mvc.perform(get("/api/admin/merchants/code-suggestion").param("name", "x")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/admin/merchants/code-suggestion").param("name", " ").with(admin()))
                .andExpect(status().isBadRequest());
    }
}
