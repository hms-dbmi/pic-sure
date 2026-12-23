package edu.harvard.hms.dbmi.avillach.testsupport.logging;

/**
 * One log call that carried a credential. It records where the call came from and what shape matched, never the logged text.
 *
 * @param loggerName the name of the logger the call was made on
 * @param level the level of the call, whether or not that level was enabled
 * @param pattern the credential shape the message or its throwable matched
 */
public record CredentialSighting(String loggerName, String level, CredentialPattern pattern) {

    /**
     * @return a one-line description naming the logger, level and credential shape
     */
    public String describe() {
        return loggerName + " logged " + pattern.description() + " at " + level;
    }
}
