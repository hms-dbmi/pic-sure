package edu.harvard.hms.dbmi.avillach.auth.model;

import edu.harvard.hms.dbmi.avillach.auth.entity.Application;
import edu.harvard.hms.dbmi.avillach.auth.utils.AuthNaming;
import org.apache.commons.lang3.StringUtils;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.userdetails.UserDetails;

import java.util.Collection;
import java.util.List;

/**
 * A registered application as the principal of a request authenticated with its application token. Applications hold no authorities, with
 * one exception: the secret scanning application holds {@code LEAKED_TOKEN_REVOKER}, which is what lets it call the leaked-token endpoints.
 */
public class CustomApplicationDetails implements UserDetails {

    private final Application application;
    private final boolean leakedTokenRevoker;

    /**
     * Creates the details of an application that holds no authorities.
     *
     * @param authenticatedApplication the application, or null when none was found
     */
    public CustomApplicationDetails(Application authenticatedApplication) {
        this(authenticatedApplication, null);
    }

    /**
     * Creates the details of an application, which is the secret scanning application when its name is the configured one.
     *
     * @param authenticatedApplication the application, or null when none was found
     * @param secretScanningApplicationName the configured {@code secret.scanning.application.name}; blank or null matches no application
     */
    public CustomApplicationDetails(Application authenticatedApplication, String secretScanningApplicationName) {
        this.application = authenticatedApplication;
        this.leakedTokenRevoker = authenticatedApplication != null && StringUtils.isNotBlank(secretScanningApplicationName)
            && secretScanningApplicationName.equals(authenticatedApplication.getName());
    }

    @Override
    public Collection<? extends GrantedAuthority> getAuthorities() {
        return leakedTokenRevoker ? List.of(new SimpleGrantedAuthority(AuthNaming.AuthRoleNaming.LEAKED_TOKEN_REVOKER)) : List.of();
    }

    /**
     * Tells whether this is the secret scanning application, the one application allowed on the leaked-token endpoints.
     *
     * @return true when the application holds {@code LEAKED_TOKEN_REVOKER}
     */
    public boolean isLeakedTokenRevoker() {
        return leakedTokenRevoker;
    }

    @Override
    public String getPassword() {
        return null;
    }

    @Override
    public String getUsername() {
        return this.application.getName();
    }

    @Override
    public boolean isAccountNonExpired() {
        return true;
    }

    @Override
    public boolean isAccountNonLocked() {
        return true;
    }

    @Override
    public boolean isCredentialsNonExpired() {
        return true;
    }

    @Override
    public boolean isEnabled() {
        return true;
    }

    public Application getApplication() {
        return application;
    }
}
