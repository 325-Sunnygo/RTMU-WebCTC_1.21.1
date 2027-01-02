package org.webctc.graphql;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 本家の schema (webctc.graphqls)。どの欄が何の型か。画面は __typename が無いと読み捨てる */
final class Schema {
    private static final Pattern TYPE = Pattern.compile("(?ms)^type (\\w+) \\{(.*?)^}");
    private static final Pattern FIELD = Pattern.compile("(?m)^\\s+(\\w+)(?:\\([^)]*\\))?:\\s*\\[?(\\w+)");
    private static final Map<String, Map<String, String>> TYPES = new HashMap<>();

    static {
        try (InputStream input = Schema.class.getResourceAsStream("/assets/webctc/webctc.graphqls")) {
            Matcher type = TYPE.matcher(new String(input.readAllBytes(), StandardCharsets.UTF_8));
            while (type.find()) {
                Map<String, String> fields = new HashMap<>();
                Matcher field = FIELD.matcher(type.group(2));
                while (field.find()) {
                    fields.put(field.group(1), field.group(2));
                }
                TYPES.put(type.group(1), fields);
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private Schema() {
    }

    /** 型 parent の欄 field の型。並びなら中身の型 */
    static String type(String parent, String field) {
        return TYPES.getOrDefault(parent, Map.of()).get(field);
    }
}
