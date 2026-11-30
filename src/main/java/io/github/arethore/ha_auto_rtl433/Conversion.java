package io.github.arethore.ha_auto_rtl433;

import java.util.Map;
import com.googlecode.aviator.AviatorEvaluator;
import com.googlecode.aviator.Expression;
import com.googlecode.aviator.runtime.function.AbstractFunction;
import com.googlecode.aviator.runtime.type.AviatorDouble;
import com.googlecode.aviator.runtime.type.AviatorObject;

final class Conversion {
    static {
        AviatorEvaluator.getInstance().useLRUExpressionCache(256);
        AviatorEvaluator.addFunction(new AbstractFunction() {
            @Override
            public String getName() {
                return "round";
            }

            @Override
            public AviatorObject call(Map<String, Object> env, AviatorObject arg1) {
                Object value = arg1.getValue(env);
                double d = toDouble(value);
                return new AviatorDouble(Math.round(d));
            }
        });
    }
    static Expression compile(String expression) {
        return AviatorEvaluator.compile(expression, true);
    }

    static Object evaluate(String expression, Object value) {
        if (expression == null || expression.isBlank() || value == null) return value;
        return compile(expression).execute(Map.of("value", coerceOperand(value)));
    }

    private static Object coerceOperand(Object value) {
        if (value instanceof Number || value instanceof Boolean) {
            return value;
        }
        if (value instanceof String str) {
            try {
                if (str.contains(".")) {
                    return Double.parseDouble(str);
                }
                return Long.parseLong(str);
            } catch (NumberFormatException ignored) {
                // fallback to original string
            }
        }
        return value;
    }

    private static double toDouble(Object value) {
        if (value instanceof Number number) {
            return number.doubleValue();
        }
        if (value instanceof String str) {
            try {
                return Double.parseDouble(str);
            } catch (NumberFormatException ignored) {
            }
        }
        throw new IllegalArgumentException("Cannot convert value '" + value + "' to double");
    }

}
