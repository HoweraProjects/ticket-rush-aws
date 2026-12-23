package demo.ticket.user;

import java.util.Optional;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class UserRepository {

    private final JdbcClient jdbc;

    public UserRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<AppUser> findByUsername(String username) {
        return jdbc.sql("""
                        SELECT id, username, password_hash, role
                        FROM app_user
                        WHERE username = :username
                        """)
                .param("username", username)
                .query(AppUser.class)
                .optional();
    }

    public boolean adminExists() {
        return jdbc.sql("SELECT EXISTS (SELECT 1 FROM app_user WHERE role = 'ADMIN')")
                .query(Boolean.class)
                .single();
    }

    /** 多節點同時啟動也安全：帳號已存在就什麼都不做。回傳實際新增的筆數。 */
    public int insertIfAbsent(String username, String passwordHash, Role role) {
        return jdbc.sql("""
                        INSERT INTO app_user (username, password_hash, role)
                        VALUES (:username, :passwordHash, :role)
                        ON CONFLICT (username) DO NOTHING
                        """)
                .param("username", username)
                .param("passwordHash", passwordHash)
                .param("role", role.name())
                .update();
    }

    /** 以一個敘述建立 prefix0001～prefixNNNN；已存在的帳號略過。回傳實際新增的筆數。 */
    public int insertBuyers(String prefix, int count, String passwordHash) {
        return jdbc.sql("""
                        INSERT INTO app_user (username, password_hash, role)
                        SELECT :prefix || lpad(g::text, 4, '0'), :passwordHash, 'BUYER'
                        FROM generate_series(1, :count) AS g
                        ON CONFLICT (username) DO NOTHING
                        """)
                .param("prefix", prefix)
                .param("passwordHash", passwordHash)
                .param("count", count)
                .update();
    }
}
