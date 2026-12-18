package edu.harvard.hms.dbmi.avillach.auth.model;

import edu.harvard.hms.dbmi.avillach.auth.entity.User;
import edu.harvard.hms.dbmi.avillach.auth.utils.AuthNaming;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.userdetails.UserDetails;

import java.util.ArrayList;
import java.util.Collection;

/**
 * A user as the principal of a request. Its authorities are the names of its privileges, except {@code LEAKED_TOKEN_REVOKER}: within PSAMA
 * that authority belongs to the secret scanning application alone, so a privilege given that name does not confer it.
 */
public class CustomUserDetails implements UserDetails {

    private final User user;
    private final Collection<? extends GrantedAuthority> authorities;

    public CustomUserDetails(User user) {
        this.user = user;
        if (user != null && user.getRoles() != null) {
            this.authorities = new ArrayList<>(user.getTotalPrivilege().stream()
                    .filter(privilege -> !AuthNaming.AuthRoleNaming.LEAKED_TOKEN_REVOKER.equals(privilege.getName()))
                    .map(privilege-> new SimpleGrantedAuthority(privilege.getName()))
                    .toList());
        } else {
            this.authorities = new ArrayList<>();
        }
    }

    @Override
    public Collection<? extends GrantedAuthority> getAuthorities() {
        return this.authorities;
    }

    @Override
    public String getPassword() {
        return null;
    }

    @Override
    public String getUsername() {
        return this.user.getEmail();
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

    public User getUser() {
        return user;
    }
}
