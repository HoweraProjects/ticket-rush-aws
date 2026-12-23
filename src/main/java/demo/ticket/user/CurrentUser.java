package demo.ticket.user;

import java.io.Serial;
import java.util.Collection;
import java.util.List;

import org.springframework.security.core.CredentialsContainer;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.userdetails.UserDetails;

/** 登入後放在 SecurityContext 的使用者；會隨 session 序列化存進資料庫，所以只放必要欄位。 */
public final class CurrentUser implements UserDetails, CredentialsContainer {

    @Serial
    private static final long serialVersionUID = 1L;

    private final long id;
    private final String username;
    private final Role role;
    private String passwordHash;

    public CurrentUser(long id, String username, Role role, String passwordHash) {
        this.id = id;
        this.username = username;
        this.role = role;
        this.passwordHash = passwordHash;
    }

    public static CurrentUser from(AppUser user) {
        return new CurrentUser(user.id(), user.username(), Role.valueOf(user.role()), user.passwordHash());
    }

    public long id() {
        return id;
    }

    public Role role() {
        return role;
    }

    @Override
    public String getUsername() {
        return username;
    }

    @Override
    public String getPassword() {
        return passwordHash;
    }

    @Override
    public Collection<? extends GrantedAuthority> getAuthorities() {
        return List.of(new SimpleGrantedAuthority("ROLE_" + role.name()));
    }

    /** 驗證完成後清掉雜湊，避免存進 session。 */
    @Override
    public void eraseCredentials() {
        this.passwordHash = null;
    }
}
