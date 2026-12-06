package com.traceability.integrations.shopify;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Returns → Shopify R1 (2026-12-06): the scopes Shopify asks a merchant to approve (shopify.app.toml
 * [access_scopes], managed install) and the scopes Traced declares (application.yml shopify.scopes — the consent
 * URL, the token re-exchange guard, the owner's "new permissions" notice) must be the SAME set. If they drift, the
 * notice shows forever for a scope Shopify never asks for, or never shows for one it does.
 */
public class ShopifyScopeListsTest {

    private static final Pattern TOML_SCOPES = Pattern.compile("(?m)^scopes\\s*=\\s*\"([^\"]*)\"\\s*$");
    private static final Pattern YML_SCOPES = Pattern.compile("(?m)^\\s+scopes:\\s*\\$\\{SHOPIFY_SCOPES:([^}]*)}\\s*$");

    static Set<String> tomlScopes() throws IOException {
        return single(TOML_SCOPES, Files.readString(Path.of("shopify.app.toml"), StandardCharsets.UTF_8), "toml");
    }

    /** application.yml's default for shopify.scopes (the value every environment runs unless SHOPIFY_SCOPES is set). */
    public static Set<String> ymlScopes() throws IOException {
        return single(YML_SCOPES,
            Files.readString(Path.of("src/main/resources/application.yml"), StandardCharsets.UTF_8), "application.yml");
    }

    private static Set<String> single(Pattern p, String text, String what) {
        Matcher m = p.matcher(text);
        assertThat(m.find()).as(what + " has a scopes line").isTrue();
        String csv = m.group(1);
        assertThat(m.find()).as(what + " has exactly one scopes line").isFalse();
        List<String> parts = Arrays.stream(csv.split(",")).map(String::strip).toList();
        assertThat(parts).as(what + ": no blank entry").doesNotContain("");
        assertThat(parts).as(what + ": no duplicate").doesNotHaveDuplicates();
        return parts.stream().collect(Collectors.toCollection(TreeSet::new));
    }

    @Test
    void s1_tomlAndApplicationYml_declareTheSameScopes() throws IOException {
        assertThat(ymlScopes()).isEqualTo(tomlScopes());
    }

    @Test
    void s2_r1WriteScopesAreDeclared() throws IOException {
        assertThat(tomlScopes()).contains("write_orders", "write_merchant_managed_fulfillment_orders",
                                          "write_returns", "read_merchant_managed_fulfillment_orders");
    }

    @Test
    void s3_readMarketsStaysOptional() throws IOException {
        // L1b-2: read_markets is an optional scope only — never required (no merchant re-prompted for it).
        assertThat(tomlScopes()).doesNotContain("read_markets");
        assertThat(ymlScopes()).doesNotContain("read_markets");
    }
}
