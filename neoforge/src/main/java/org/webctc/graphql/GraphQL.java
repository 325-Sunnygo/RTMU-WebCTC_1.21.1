package org.webctc.graphql;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * GraphQL の文を読み、resolver が返した値 (Map・List・数・文字列) から、求められた欄だけを取り出す。
 * 本家の schema (欄に引数を持つのは一番上だけ) に足りる範囲を実装している
 */
public final class GraphQL {
    /** 本家の制限 */
    private static final int MAX_DOCUMENT = 32_768, MAX_DEPTH = 16, MAX_NODES = 500;

    public record Field(String key, String name, Map<String, Object> arguments, List<Object> selections) {
    }

    private record Spread(String fragment) {
    }

    private record Inline(List<Object> selections) {
    }

    private record Variable(String name) {
    }

    /** kind: query mutation subscription */
    public record Operation(String kind, String name, Map<String, Object> defaults, List<Object> selections) {
    }

    public record Document(List<Operation> operations, Map<String, List<Object>> fragments) {
        /** 名前の操作。名前が無ければ 1 つだけの操作 */
        public Operation operation(String name) {
            List<Operation> found = this.operations.stream().filter(o -> name == null || name.equals(o.name)).toList();
            if (found.size() != 1) {
                throw new IllegalArgumentException("Operation not found");
            }
            return found.get(0);
        }

        /** 一番上の欄。断片も開く */
        public List<Field> rootFields(Operation operation) {
            List<Field> fields = new ArrayList<>();
            this.collect(operation.selections, fields);
            return fields;
        }

        private void collect(List<Object> selections, List<Field> out) {
            for (Object selection : selections) {
                switch (selection) {
                    case Field field -> out.add(field);
                    case Spread spread -> this.collect(this.fragment(spread.fragment), out);
                    case Inline inline -> this.collect(inline.selections, out);
                    default -> throw new IllegalStateException();
                }
            }
        }

        private List<Object> fragment(String name) {
            List<Object> found = this.fragments.get(name);
            if (found == null) {
                throw new IllegalArgumentException("Unknown fragment " + name);
            }
            return found;
        }

        /** 引数の中の変数を値に置き換える */
        public Map<String, Object> arguments(Field field, Operation operation, Map<String, Object> variables) {
            Map<String, Object> resolved = new LinkedHashMap<>();
            field.arguments.forEach((name, value) -> resolved.put(name, resolve(value, operation, variables)));
            return resolved;
        }

        private static Object resolve(Object value, Operation operation, Map<String, Object> variables) {
            return switch (value) {
                case Variable variable -> variables.containsKey(variable.name) ? variables.get(variable.name) : operation.defaults.get(variable.name);
                case List<?> list -> list.stream().map(item -> resolve(item, operation, variables)).toList();
                case Map<?, ?> map -> {
                    Map<String, Object> out = new LinkedHashMap<>();
                    map.forEach((k, v) -> out.put((String) k, resolve(v, operation, variables)));
                    yield out;
                }
                case null, default -> value;
            };
        }

        /** value から selections の欄だけを取り出す。type: value の型 */
        public Object select(Object value, List<Object> selections, String type) {
            if (value instanceof List<?> list) {
                List<Object> out = new ArrayList<>(list.size());
                for (Object item : list) {
                    out.add(this.select(item, selections, type));
                }
                return out;
            }
            if (!(value instanceof Map<?, ?> map) || selections.isEmpty()) {
                return value;
            }
            Map<String, Object> out = new LinkedHashMap<>();
            this.selectInto(map, selections, type, out);
            return out;
        }

        private void selectInto(Map<?, ?> map, List<Object> selections, String type, Map<String, Object> out) {
            for (Object selection : selections) {
                switch (selection) {
                    case Field field -> {
                        Object child = field.name.equals("__typename") ? type : map.get(field.name);
                        if (child instanceof Function<?, ?> lazy) {
                            @SuppressWarnings("unchecked")
                            Function<Map<String, Object>, Object> call = (Function<Map<String, Object>, Object>) lazy;
                            child = call.apply(field.arguments);
                        }
                        out.put(field.key, this.select(child, field.selections, Schema.type(type, field.name)));
                    }
                    case Spread spread -> this.selectInto(map, this.fragment(spread.fragment), type, out);
                    case Inline inline -> this.selectInto(map, inline.selections, type, out);
                    default -> throw new IllegalStateException();
                }
            }
        }
    }

    private final String text;
    private int at;
    private int nodes;

    private GraphQL(String text) {
        this.text = text;
    }

    public static Document parse(String text) {
        if (text == null || text.length() > MAX_DOCUMENT) {
            throw new IllegalArgumentException("GraphQL document is too large");
        }
        GraphQL parser = new GraphQL(text);
        List<Operation> operations = new ArrayList<>();
        Map<String, List<Object>> fragments = new LinkedHashMap<>();
        while (parser.peek() != 0) {
            if (parser.peek() == '{') {
                operations.add(new Operation("query", null, Map.of(), parser.selections(0)));
                continue;
            }
            String word = parser.name();
            if (word.equals("fragment")) {
                String name = parser.name();
                parser.expectName("on");
                parser.name();
                parser.directives();
                fragments.put(name, parser.selections(0));
            } else if (word.equals("query") || word.equals("mutation") || word.equals("subscription")) {
                String name = parser.peek() == '(' || parser.peek() == '{' || parser.peek() == '@' ? null : parser.name();
                Map<String, Object> defaults = new LinkedHashMap<>();
                if (parser.take('(')) {
                    while (!parser.take(')')) {
                        parser.expect('$');
                        String variable = parser.name();
                        parser.expect(':');
                        parser.type();
                        if (parser.take('=')) {
                            defaults.put(variable, parser.value());
                        }
                        parser.directives();
                    }
                }
                parser.directives();
                operations.add(new Operation(word, name, defaults, parser.selections(0)));
            } else {
                throw new IllegalArgumentException("Unexpected " + word);
            }
        }
        return new Document(operations, fragments);
    }

    private List<Object> selections(int depth) {
        if (depth > MAX_DEPTH) {
            throw new IllegalArgumentException("GraphQL selection is too deep");
        }
        this.expect('{');
        List<Object> out = new ArrayList<>();
        while (!this.take('}')) {
            if (++this.nodes > MAX_NODES) {
                throw new IllegalArgumentException("GraphQL selection is too large");
            }
            if (this.text.startsWith("...", this.at)) {
                this.at += 3;
                if (this.peek() == '{' || this.peek() == '@') {
                    this.directives();
                    out.add(new Inline(this.selections(depth + 1)));
                    continue;
                }
                String name = this.name();
                if (name.equals("on")) {
                    this.name();
                    this.directives();
                    out.add(new Inline(this.selections(depth + 1)));
                } else {
                    this.directives();
                    out.add(new Spread(name));
                }
                continue;
            }
            String key = this.name(), name = key;
            if (this.take(':')) {
                name = this.name();
            }
            Map<String, Object> arguments = this.peek() == '(' ? this.arguments() : Map.of();
            this.directives();
            out.add(new Field(key, name, arguments, this.peek() == '{' ? this.selections(depth + 1) : List.of()));
        }
        return out;
    }

    private Map<String, Object> arguments() {
        this.expect('(');
        Map<String, Object> out = new LinkedHashMap<>();
        while (!this.take(')')) {
            String name = this.name();
            this.expect(':');
            out.put(name, this.value());
        }
        return out;
    }

    /** @include などは本家の画面が使わないので読み飛ばす */
    private void directives() {
        while (this.take('@')) {
            this.name();
            if (this.peek() == '(') {
                this.arguments();
            }
        }
    }

    private void type() {
        if (this.take('[')) {
            this.type();
            this.expect(']');
        } else {
            this.name();
        }
        this.take('!');
    }

    private Object value() {
        char c = this.peek();
        if (c == '$') {
            this.at++;
            return new Variable(this.name());
        }
        if (c == '[') {
            this.at++;
            List<Object> list = new ArrayList<>();
            while (!this.take(']')) {
                list.add(this.value());
            }
            return list;
        }
        if (c == '{') {
            this.at++;
            Map<String, Object> map = new LinkedHashMap<>();
            while (!this.take('}')) {
                String name = this.name();
                this.expect(':');
                map.put(name, this.value());
            }
            return map;
        }
        if (c == '"') {
            return this.string();
        }
        if (c == '-' || Character.isDigit(c)) {
            int start = this.at;
            while (this.at < this.text.length() && "+-.eE0123456789".indexOf(this.text.charAt(this.at)) >= 0) {
                this.at++;
            }
            String number = this.text.substring(start, this.at);
            return number.matches("-?\\d+") ? (Object) Long.parseLong(number) : (Object) Double.parseDouble(number);
        }
        String word = this.name();
        return switch (word) {
            case "true" -> true;
            case "false" -> false;
            case "null" -> null;
            default -> word;
        };
    }

    private String string() {
        boolean block = this.text.startsWith("\"\"\"", this.at);
        this.at += block ? 3 : 1;
        StringBuilder out = new StringBuilder();
        while (true) {
            if (this.at >= this.text.length()) {
                throw new IllegalArgumentException("Unterminated string");
            }
            char c = this.text.charAt(this.at);
            if (block ? this.text.startsWith("\"\"\"", this.at) : c == '"') {
                this.at += block ? 3 : 1;
                return out.toString();
            }
            this.at++;
            if (c == '\\' && !block) {
                char escaped = this.text.charAt(this.at++);
                switch (escaped) {
                    case 'n' -> out.append('\n');
                    case 't' -> out.append('\t');
                    case 'r' -> out.append('\r');
                    case 'b' -> out.append('\b');
                    case 'f' -> out.append('\f');
                    case 'u' -> {
                        out.append((char) Integer.parseInt(this.text.substring(this.at, this.at + 4), 16));
                        this.at += 4;
                    }
                    default -> out.append(escaped);
                }
            } else {
                out.append(c);
            }
        }
    }

    /** 空白・コンマ・コメントを飛ばした次の文字。終わりなら 0 */
    private char peek() {
        while (this.at < this.text.length()) {
            char c = this.text.charAt(this.at);
            if (c == '#') {
                while (this.at < this.text.length() && this.text.charAt(this.at) != '\n') {
                    this.at++;
                }
            } else if (c == ',' || c == '\uFEFF' || Character.isWhitespace(c)) {
                this.at++;
            } else {
                return c;
            }
        }
        return 0;
    }

    private boolean take(char wanted) {
        if (this.peek() != wanted) {
            return false;
        }
        this.at++;
        return true;
    }

    private void expect(char wanted) {
        if (!this.take(wanted)) {
            throw new IllegalArgumentException("Expected " + wanted + " at " + this.at);
        }
    }

    private String name() {
        char first = this.peek();
        int start = this.at;
        while (this.at < this.text.length() && (Character.isLetterOrDigit(this.text.charAt(this.at)) || this.text.charAt(this.at) == '_')) {
            this.at++;
        }
        if (start == this.at) {
            throw new IllegalArgumentException("Expected a name at " + start + " (" + first + ")");
        }
        return this.text.substring(start, this.at);
    }

    private void expectName(String wanted) {
        if (!this.name().equals(wanted)) {
            throw new IllegalArgumentException("Expected " + wanted);
        }
    }
}
