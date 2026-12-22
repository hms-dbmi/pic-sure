package edu.harvard.hms.dbmi.avillach.conventions.auditfixtures.tokenforwarding.declared;

import edu.harvard.hms.dbmi.avillach.commons.audit.AbstractAuditLoggingFilter;

/** An abstract filter that leaves the choice to its concrete subclasses, so the rule does not ask it to declare one. */
public abstract class PartialFilter extends AbstractAuditLoggingFilter {}
