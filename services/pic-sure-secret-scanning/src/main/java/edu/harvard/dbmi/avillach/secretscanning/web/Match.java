package edu.harvard.dbmi.avillach.secretscanning.web;

/**
 * One secret GitHub reported. Only the token is always present; GitHub's URL, source and type may each be null. Never log one: GitHub's
 * metadata must not reach the logs, and the default {@code toString} prints the token.
 */
public record Match(String token, String url, String source, String githubType) {
}
