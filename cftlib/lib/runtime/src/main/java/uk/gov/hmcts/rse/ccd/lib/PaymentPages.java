package uk.gov.hmcts.rse.ccd.lib;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The pages of the GOV.UK Pay stand-in, rendered from the templates under the payments resources. {@code {{name}}}
 * is replaced with the HTML-escaped value, and {@code {{{name}}}} with the value as it is, for markup the caller
 * has built from escaped parts.
 */
public final class PaymentPages {

    private static final Pattern PLACEHOLDER = Pattern.compile("\\{\\{\\{(\\w+)}}}|\\{\\{(\\w+)}}");

    private PaymentPages() {
    }

    /**
     * A page: the named fragment, rendered with the values, inside the layout.
     */
    public static String page(String title, String fragment, Map<String, String> values) {
        var script = "card-details".equals(fragment)
            ? "  <script src=\"/payment-web/assets/card-details.js\"></script>\n" : "";
        return render("layout.html", Map.of(
            "title", title,
            "content", render(fragment + ".html", values),
            "script", script));
    }

    public static String asset(String name) {
        return resource(name);
    }

    static String render(String template, Map<String, String> values) {
        var matcher = PLACEHOLDER.matcher(resource(template));
        var result = new StringBuilder();
        while (matcher.find()) {
            var raw = matcher.group(1);
            var value = values.getOrDefault(raw != null ? raw : matcher.group(2), "");
            matcher.appendReplacement(result, Matcher.quoteReplacement(raw != null ? value : escape(value)));
        }
        matcher.appendTail(result);
        return result.toString();
    }

    public static String escape(String value) {
        if (value == null) {
            return "";
        }
        var escaped = new StringBuilder(value.length());
        for (var c : value.toCharArray()) {
            switch (c) {
                case '&' -> escaped.append("&amp;");
                case '<' -> escaped.append("&lt;");
                case '>' -> escaped.append("&gt;");
                case '"' -> escaped.append("&quot;");
                case '\'' -> escaped.append("&#39;");
                default -> escaped.append(c);
            }
        }
        return escaped.toString();
    }

    private static String resource(String name) {
        try (var in = PaymentPages.class.getResourceAsStream("/payments/" + name)) {
            if (in == null) {
                throw new IllegalStateException("No payment page resource " + name);
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
