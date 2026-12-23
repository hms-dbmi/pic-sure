package edu.harvard.hms.dbmi.avillach.auth.rest;

import static org.junit.jupiter.api.Assertions.*;

import edu.harvard.dbmi.avillach.logging.AuditEvent;
import edu.harvard.hms.dbmi.avillach.auth.model.request.AuthenticationRequest;
import edu.harvard.hms.dbmi.avillach.auth.model.request.LeakedTokenRequest;
import edu.harvard.hms.dbmi.avillach.auth.model.request.OpenAccessValidationRequest;
import edu.harvard.hms.dbmi.avillach.auth.model.request.TokenIdentityRequest;
import edu.harvard.hms.dbmi.avillach.auth.model.request.TokenInspectionRequest;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;

import java.lang.reflect.Method;
import java.util.List;
import java.util.UUID;

class ControllerAuditEventTest {

    private void assertAuditEvent(Class<?> controller, String methodName, Class<?>[] params, String expectedType, String expectedAction)
        throws Exception {
        Method method = controller.getMethod(methodName, params);
        AuditEvent event = method.getAnnotation(AuditEvent.class);
        assertNotNull(event, controller.getSimpleName() + "." + methodName + " missing @AuditEvent");
        assertEquals(expectedType, event.type(), controller.getSimpleName() + "." + methodName + " wrong type");
        assertEquals(expectedAction, event.action(), controller.getSimpleName() + "." + methodName + " wrong action");
    }

    @Test
    void authenticationController() throws Exception {
        Class<?> c = AuthenticationController.class;
        // authentication(String idpProvider, AuthenticationRequest authRequest, HttpServletRequest request)
        assertAuditEvent(
            c, "authentication", new Class[] {String.class, AuthenticationRequest.class, HttpServletRequest.class}, "AUTH", "auth.login"
        );
    }

    @Test
    void tokenController() throws Exception {
        Class<?> c = TokenController.class;
        // inspectToken(TokenInspectionRequest inspection, HttpServletRequest request)
        assertAuditEvent(
            c, "inspectToken", new Class[] {TokenInspectionRequest.class, HttpServletRequest.class}, "ACCESS", "token.introspect"
        );
        // refreshToken(String authorizationHeader, HttpServletRequest request)
        assertAuditEvent(c, "refreshToken", new Class[] {String.class, HttpServletRequest.class}, "ACCESS", "token.refresh");
        assertAuditEvent(
            c, "identity", new Class[] {TokenIdentityRequest.class, HttpServletRequest.class}, "ACCESS", "token.verify_identity"
        );
    }

    @Test
    void userController() throws Exception {
        Class<?> c = UserController.class;
        // getUserById(String userId, HttpServletRequest request)
        assertAuditEvent(c, "getUserById", new Class[] {UUID.class, HttpServletRequest.class}, "OTHER", "user.read");
        // getUserAll()
        assertAuditEvent(c, "getUserAll", new Class[] {}, "OTHER", "user.list");
        // addUser(List<UserCreateRequest> users, HttpServletRequest request)
        assertAuditEvent(c, "addUser", new Class[] {List.class, HttpServletRequest.class}, "ADMIN", "user.modify");
        // updateUser(List<UserUpdateRequest> users, HttpServletRequest request)
        assertAuditEvent(c, "updateUser", new Class[] {List.class, HttpServletRequest.class}, "ADMIN", "user.modify");
        // getCurrentUser(String authorizationHeader, Boolean hasToken)
        assertAuditEvent(c, "getCurrentUser", new Class[] {String.class, Boolean.class}, "ACCESS", "user.profile");
        // refreshUserToken(HttpHeaders httpHeaders, HttpServletRequest request)
        assertAuditEvent(c, "refreshUserToken", new Class[] {HttpHeaders.class, HttpServletRequest.class}, "ACCESS", "user.profile");
        // getUserConsents()
        assertAuditEvent(c, "getUserConsents", new Class[] {}, "ACCESS", "user.profile");
    }

    @Test
    void roleController() throws Exception {
        Class<?> c = RoleController.class;
        // getRoleById(UUID roleId)
        assertAuditEvent(c, "getRoleById", new Class[] {UUID.class}, "OTHER", "role.read");
        // getRoleAll()
        assertAuditEvent(c, "getRoleAll", new Class[] {}, "OTHER", "role.list");
        // addRole(List<RoleCreateRequest> roles, HttpServletRequest request)
        assertAuditEvent(c, "addRole", new Class[] {List.class, HttpServletRequest.class}, "ADMIN", "role.modify");
        // updateRole(List<RoleUpdateRequest> roles, HttpServletRequest request)
        assertAuditEvent(c, "updateRole", new Class[] {List.class, HttpServletRequest.class}, "ADMIN", "role.modify");
        // removeById(UUID roleId, HttpServletRequest request)
        assertAuditEvent(c, "removeById", new Class[] {UUID.class, HttpServletRequest.class}, "ADMIN", "role.delete");
    }

    @Test
    void privilegeController() throws Exception {
        Class<?> c = PrivilegeController.class;
        // getPrivilegeById(String privilegeId)
        assertAuditEvent(c, "getPrivilegeById", new Class[] {UUID.class}, "OTHER", "privilege.read");
        // getPrivilegeAll()
        assertAuditEvent(c, "getPrivilegeAll", new Class[] {}, "OTHER", "privilege.list");
        // addPrivilege(List<PrivilegeCreateRequest> privileges, HttpServletRequest request)
        assertAuditEvent(c, "addPrivilege", new Class[] {List.class, HttpServletRequest.class}, "ADMIN", "privilege.modify");
        // updatePrivilege(List<PrivilegeUpdateRequest> privileges, HttpServletRequest request)
        assertAuditEvent(c, "updatePrivilege", new Class[] {List.class, HttpServletRequest.class}, "ADMIN", "privilege.modify");
        // removeById(String privilegeId, HttpServletRequest request)
        assertAuditEvent(c, "removeById", new Class[] {UUID.class, HttpServletRequest.class}, "ADMIN", "privilege.delete");
    }

    @Test
    void accessRuleController() throws Exception {
        Class<?> c = AccessRuleController.class;
        // getAccessRuleById(UUID accessRuleId)
        assertAuditEvent(c, "getAccessRuleById", new Class[] {UUID.class}, "OTHER", "access_rule.read");
        // getAccessRuleAll()
        assertAuditEvent(c, "getAccessRuleAll", new Class[] {}, "OTHER", "access_rule.list");
        // addAccessRule(List<AccessRuleCreateRequest> accessRuleRequests, HttpServletRequest request)
        assertAuditEvent(c, "addAccessRule", new Class[] {List.class, HttpServletRequest.class}, "ADMIN", "access_rule.modify");
        // updateAccessRule(List<AccessRuleUpdateRequest> accessRules, HttpServletRequest request)
        assertAuditEvent(c, "updateAccessRule", new Class[] {List.class, HttpServletRequest.class}, "ADMIN", "access_rule.modify");
        // removeById(UUID accessRuleId, HttpServletRequest request)
        assertAuditEvent(c, "removeById", new Class[] {UUID.class, HttpServletRequest.class}, "ADMIN", "access_rule.delete");
        // getAllTypes()
        assertAuditEvent(c, "getAllTypes", new Class[] {}, "OTHER", "access_rule.types");
    }

    @Test
    void applicationController() throws Exception {
        Class<?> c = ApplicationController.class;
        // getApplicationById(UUID applicationId)
        assertAuditEvent(c, "getApplicationById", new Class[] {UUID.class}, "OTHER", "application.read");
        // getApplicationAll()
        assertAuditEvent(c, "getApplicationAll", new Class[] {}, "OTHER", "application.list");
        // addApplication(List<ApplicationCreateRequest> applications, HttpServletRequest request)
        assertAuditEvent(c, "addApplication", new Class[] {List.class, HttpServletRequest.class}, "ADMIN", "application.modify");
        // updateApplication(List<ApplicationUpdateRequest> applications, HttpServletRequest request)
        assertAuditEvent(c, "updateApplication", new Class[] {List.class, HttpServletRequest.class}, "ADMIN", "application.modify");
        // refreshApplicationToken(UUID applicationId, HttpServletRequest request)
        assertAuditEvent(
            c, "refreshApplicationToken", new Class[] {UUID.class, HttpServletRequest.class}, "ADMIN", "application.token_refresh"
        );
        // removeById(UUID applicationId, HttpServletRequest request)
        assertAuditEvent(c, "removeById", new Class[] {UUID.class, HttpServletRequest.class}, "ADMIN", "application.delete");
    }

    @Test
    void termsOfServiceController() throws Exception {
        Class<?> c = TermsOfServiceController.class;
        // getLatestTermsOfService()
        assertAuditEvent(c, "getLatestTermsOfService", new Class[] {}, "ACCESS", "tos.view");
        // updateTermsOfService(String html, HttpServletRequest request)
        assertAuditEvent(c, "updateTermsOfService", new Class[] {String.class, HttpServletRequest.class}, "ADMIN", "tos.update");
        // hasUserAcceptedTOS()
        assertAuditEvent(c, "hasUserAcceptedTOS", new Class[] {}, "ACCESS", "tos.view");
        // acceptTermsOfService(HttpServletRequest request)
        assertAuditEvent(c, "acceptTermsOfService", new Class[] {HttpServletRequest.class}, "ACCESS", "tos.accept");
    }

    @Test
    void openAccessController() throws Exception {
        Class<?> c = OpenAccessController.class;
        // validate(OpenAccessValidationRequest validation, HttpServletRequest request)
        assertAuditEvent(
            c, "validate", new Class[] {OpenAccessValidationRequest.class, HttpServletRequest.class}, "ACCESS", "open.validate"
        );
        assertAuditEvent(c, "createSession", new Class[] {HttpServletRequest.class}, "ACCESS", "open_session.create");
    }

    @Test
    void apiKeyController() throws Exception {
        Class<?> c = ApiKeyController.class;
        assertAuditEvent(
            c, "createUserKey",
            new Class[] {edu.harvard.hms.dbmi.avillach.auth.model.request.UserApiKeyRequest.class, HttpServletRequest.class}, "ACCESS",
            "api_key.create"
        );
        assertAuditEvent(
            c, "listKeys", new Class[] {int.class, int.class, edu.harvard.hms.dbmi.avillach.auth.enums.ApiKeyType.class}, "OTHER",
            "api_key.list"
        );
        assertAuditEvent(
            c, "createPlatformKey",
            new Class[] {edu.harvard.hms.dbmi.avillach.auth.model.request.PlatformApiKeyRequest.class, HttpServletRequest.class}, "ADMIN",
            "api_key.platform.create"
        );
        assertAuditEvent(c, "revokeKey", new Class[] {String.class, HttpServletRequest.class}, "ADMIN", "api_key.revoke");
    }

    @Test
    void leakedTokenController() throws Exception {
        Class<?> c = LeakedTokenController.class;
        Class<?>[] params = {String.class, LeakedTokenRequest.class, HttpServletRequest.class};
        assertAuditEvent(c, "lookup", params, "OTHER", "leaked_token.lookup");
        assertAuditEvent(c, "revoke", params, "ADMIN", "leaked_token.revoke");
    }

    @Test
    void connectionWebController() throws Exception {
        Class<?> c = ConnectionWebController.class;
        // getConnectionById(String connectionId)
        assertAuditEvent(c, "getConnectionById", new Class[] {String.class}, "OTHER", "connection.read");
        // getAllConnections()
        assertAuditEvent(c, "getAllConnections", new Class[] {}, "OTHER", "connection.list");
        // addConnection(List<ConnectionCreateRequest> connectionRequests, HttpServletRequest request)
        assertAuditEvent(c, "addConnection", new Class[] {List.class, HttpServletRequest.class}, "ADMIN", "connection.modify");
        // updateConnection(List<ConnectionUpdateRequest> connections, HttpServletRequest request)
        assertAuditEvent(c, "updateConnection", new Class[] {List.class, HttpServletRequest.class}, "ADMIN", "connection.modify");
        // removeById(String connectionId, HttpServletRequest request)
        assertAuditEvent(c, "removeById", new Class[] {String.class, HttpServletRequest.class}, "ADMIN", "connection.delete");
    }

    @Test
    void userMetadataMappingWebController() throws Exception {
        Class<?> c = UserMetadataMappingWebController.class;
        // getMappingsForConnection(String connection)
        assertAuditEvent(c, "getMappingsForConnection", new Class[] {String.class}, "OTHER", "mapping.read");
        // getAllMappings()
        assertAuditEvent(c, "getAllMappings", new Class[] {}, "OTHER", "mapping.list");
        // addMapping(List<UserMetadataMappingCreateRequest> mappings, HttpServletRequest request)
        assertAuditEvent(c, "addMapping", new Class[] {List.class, HttpServletRequest.class}, "ADMIN", "mapping.modify");
        // updateMapping(List<UserMetadataMappingUpdateRequest> mappings, HttpServletRequest request)
        assertAuditEvent(c, "updateMapping", new Class[] {List.class, HttpServletRequest.class}, "ADMIN", "mapping.modify");
        // removeById(String mappingId, HttpServletRequest request)
        assertAuditEvent(c, "removeById", new Class[] {UUID.class, HttpServletRequest.class}, "ADMIN", "mapping.delete");
    }

    @Test
    void cacheController() throws Exception {
        Class<?> c = CacheController.class;
        // getCacheNames()
        assertAuditEvent(c, "getCacheNames", new Class[] {}, "OTHER", "cache.list");
        // getCache(String cacheName)
        assertAuditEvent(c, "getCache", new Class[] {String.class}, "OTHER", "cache.read");
    }
}
