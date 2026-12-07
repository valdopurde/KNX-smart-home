package ee.knx.json;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Marks a Java {@code record} for automatic JSON serialization and deserialization by {@link Json}.
 */
@Target(ElementType.TYPE)
@Retention(RetentionPolicy.RUNTIME)
public @interface JsonObject {

    /**
     * When {@code true}, properties whose value is {@code null} are omitted during serialization.
     */
    boolean omitNulls() default false;
}
