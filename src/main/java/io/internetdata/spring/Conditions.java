package io.internetdata.spring;

import io.internetdata.middleware.Bound;
import io.internetdata.middleware.Condition;
import io.internetdata.model.LookupResponse;

import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * A block condition as YAML gave it to us, in the types the core matches against.
 *
 * <p>Spring's binder has no target type for the values inside a {@code Map<String, Object>}, so
 * every scalar arrives as a {@code String}: {@code is_vpn: true} binds to the string "true", and
 * {@code hits: {gte: 5}} to a plain map of strings. A condition matches a served answer by type -
 * a string want only ever matches a string member - so left alone, every condition written in
 * {@code application.yml} silently matches nothing and blocks no one. A list fares no better: the
 * binder hands {@code country: [CU, IR]} over as the map {@code {0=CU, 1=IR}}, which as a nested
 * condition matches no country at all.
 */
final class Conditions {
    private Conditions() {}

    // Deliberately narrower than Double.parseDouble, which also accepts "5d", "0x1p3", "Infinity"
    // and "NaN" - a provider slug that happens to start with a digit must stay a string.
    private static final Pattern NUMBER = Pattern.compile("-?\\d+(\\.\\d+)?([eE][-+]?\\d+)?");

    /** The bound condition, with strings read back as the booleans and numbers they were written as. */
    static List<Map<String, Object>> typed(List<Map<String, Object>> conditions) {
        if (conditions == null) {
            return null;
        }
        List<Map<String, Object>> out = new ArrayList<>(conditions.size());
        for (Map<String, Object> one : conditions) {
            Map<String, Object> typed = object(one);
            refuseFlagsForText(typed, LookupResponse.class, "");
            out.add(typed);
        }
        return out;
    }

    // YAML reads an unquoted NO, off or yes as a true or false, and the core ignores a false one, so
    // `country: NO` dropped the country and the other terms refused visitors from everywhere. The
    // types of the answer's own members say which of them are text.
    private static void refuseFlagsForText(Object want, Type type, String path) {
        Type one = type instanceof ParameterizedType list ? list.getActualTypeArguments()[0] : type;
        if (want instanceof List<?> anyOf) {
            anyOf.forEach(entry -> refuseFlagsForText(entry, one, path));
        } else if (!(one instanceof Class<?> model)) {
            return;
        } else if (want instanceof Boolean && isText(model)) {
            String member = path.substring(path.lastIndexOf('.') + 1);
            throw new IllegalArgumentException("internetdata: block condition " + path + " is " + want
                    + ", where the answer holds text. YAML reads an unquoted NO (Norway) or off as false, and"
                    + " yes or on as true: quote the value, as in " + member + ": \"NO\"");
        } else if (want instanceof Map<?, ?> members) {
            members.forEach((member, value) -> {
                Type held = typeOf(model, String.valueOf(member));
                if (held != null) {
                    refuseFlagsForText(value, held, path.isEmpty() ? String.valueOf(member) : path + "." + member);
                }
            });
        }
    }

    // A member's type in the answer's model, or null for a name it does not have.
    private static Type typeOf(Class<?> model, String member) {
        StringBuilder getter = new StringBuilder("get");
        for (String word : member.split("_")) {
            if (!word.isEmpty()) {
                getter.append(Character.toUpperCase(word.charAt(0))).append(word, 1, word.length());
            }
        }
        try {
            return model.getMethod(getter.toString()).getGenericReturnType();
        } catch (NoSuchMethodException e) {
            return null;
        }
    }

    // A string, or one of the API's named values, which its model holds as a class around the string.
    private static boolean isText(Class<?> type) {
        if (type == String.class) {
            return true;
        }
        try {
            return type.getPackageName().equals(LookupResponse.class.getPackageName())
                    && type.getMethod("getValue").getReturnType() == String.class;
        } catch (NoSuchMethodException e) {
            return false;
        }
    }

    private static Map<String, Object> object(Map<String, Object> raw) {
        Map<String, Object> out = new LinkedHashMap<>();
        raw.forEach((key, value) -> out.put(key, value(value)));
        return out;
    }

    private static Object value(Object raw) {
        if (raw instanceof Map<?, ?> map) {
            @SuppressWarnings("unchecked")
            Map<String, Object> typed = (Map<String, Object>) map;
            if (isIndexed(typed)) {
                return value(new ArrayList<>(indexed(typed)));
            }
            return isBound(typed) ? bound(typed) : object(typed);
        }
        if (raw instanceof List<?> anyOf) {
            List<Object> out = new ArrayList<>(anyOf.size());
            for (Object entry : anyOf) {
                out.add(value(entry));
            }
            refuseMixedBooleans(out);
            return out;
        }
        if (raw instanceof String text) {
            return scalar(text);
        }
        return raw;
    }

    // No member the API serves is a boolean, so reading one back is unambiguous. Digits are not:
    // asn.asn is a number while location.postal_code and location.geoname_id are strings of digits,
    // so digits read back as both, the number and the text, which the core matches as any-of. Every
    // remaining string - a country, a provider slug, a date - stays a string.
    private static Object scalar(String text) {
        String trimmed = text.trim();
        if (trimmed.equalsIgnoreCase("true")) {
            return Boolean.TRUE;
        }
        if (trimmed.equalsIgnoreCase("false")) {
            return Boolean.FALSE;
        }
        return NUMBER.matcher(trimmed).matches() ? (Object) List.of(Double.valueOf(trimmed), text) : text;
    }

    // YAML 1.1 reads an unquoted NO as false, so `country: [NO, SE]` binds the list
    // {false, SE}: Norway is dropped with no warning and nobody from there is ever blocked. No member
    // the API serves is a boolean beside text, so a list holding both is that, never what was meant.
    private static void refuseMixedBooleans(List<Object> anyOf) {
        boolean flag = anyOf.stream().anyMatch(Boolean.class::isInstance);
        boolean other = anyOf.stream().anyMatch(entry -> !(entry instanceof Boolean));
        if (flag && other) {
            throw new IllegalArgumentException("internetdata: block condition lists " + anyOf + ", a true or false"
                    + " beside other values. YAML reads an unquoted NO (Norway) as false:"
                    + " quote country and region codes, as in country: [\"NO\", \"SE\"]");
        }
    }

    // No member the API serves is named by digits, so a map keyed 0 to n - 1 is a list the binder
    // took apart, whatever order it handed the entries over in.
    private static boolean isIndexed(Map<String, Object> raw) {
        for (int i = 0; i < raw.size(); i++) {
            if (!raw.containsKey(String.valueOf(i))) {
                return false;
            }
        }
        return !raw.isEmpty();
    }

    private static List<Object> indexed(Map<String, Object> raw) {
        List<Object> out = new ArrayList<>(raw.size());
        for (int i = 0; i < raw.size(); i++) {
            out.add(raw.get(String.valueOf(i)));
        }
        return out;
    }

    private static boolean isBound(Map<String, Object> raw) {
        return !raw.isEmpty() && Condition.BOUND_KEYS.containsAll(raw.keySet());
    }

    private static Bound bound(Map<String, Object> raw) {
        Bound bound = null;
        for (Map.Entry<String, Object> entry : raw.entrySet()) {
            double value = number(entry.getValue());
            String side = entry.getKey().toLowerCase(Locale.ROOT);
            bound = switch (side) {
                case "gte" -> bound == null ? Bound.gte(value) : bound.andGte(value);
                case "gt" -> bound == null ? Bound.gt(value) : bound.andGt(value);
                case "lte" -> bound == null ? Bound.lte(value) : bound.andLte(value);
                default -> bound == null ? Bound.lt(value) : bound.andLt(value);
            };
        }
        return bound;
    }

    private static double number(Object raw) {
        if (raw instanceof Number already) {
            return already.doubleValue();
        }
        String text = String.valueOf(raw).trim();
        if (!NUMBER.matcher(text).matches()) {
            throw new IllegalArgumentException(
                    "internetdata: block condition bound " + raw + " is not a number");
        }
        return Double.parseDouble(text);
    }
}
