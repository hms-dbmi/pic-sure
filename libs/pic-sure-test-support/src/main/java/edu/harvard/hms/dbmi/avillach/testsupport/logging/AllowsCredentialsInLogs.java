package edu.harvard.hms.dbmi.avillach.testsupport.logging;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Exempts one test method from {@link NoCredentialsInLogsExtension}. Use it only for a test whose log output carries credential-shaped text
 * on purpose, such as documentation text that names the {@code Bearer} scheme, never to silence production code that logs a real
 * credential.
 */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.METHOD)
public @interface AllowsCredentialsInLogs {

    /**
     * @return why this test's log output may hold credential-shaped text; a blank reason fails the test
     */
    String reason();
}
