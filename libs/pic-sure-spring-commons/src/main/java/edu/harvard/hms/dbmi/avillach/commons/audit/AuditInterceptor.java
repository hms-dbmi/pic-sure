package edu.harvard.hms.dbmi.avillach.commons.audit;

import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerInterceptor;

import edu.harvard.dbmi.avillach.logging.AuditEvent;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/**
 * Copies the type and action of the handler method's {@link AuditEvent} annotation into the {@link AuditAttributes#EVENT_TYPE} and
 * {@link AuditAttributes#ACTION} request attributes, where an {@link AbstractAuditLoggingFilter} reads them.
 */
public class AuditInterceptor implements HandlerInterceptor {

    /**
     * Sets the audit attributes when the handler is a method annotated with {@link AuditEvent}, and leaves the request untouched otherwise.
     *
     * @param request the request being served
     * @param response the response being built
     * @param handler the handler chosen for the request
     * @return always true, so the request proceeds
     */
    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        if (handler instanceof HandlerMethod handlerMethod) {
            AuditEvent auditEvent = handlerMethod.getMethodAnnotation(AuditEvent.class);
            if (auditEvent != null) {
                request.setAttribute(AuditAttributes.EVENT_TYPE, auditEvent.type());
                request.setAttribute(AuditAttributes.ACTION, auditEvent.action());
            }
        }
        return true;
    }
}
