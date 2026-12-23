package demo.ticket.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.jdbc.support.SQLExceptionSubclassTranslator;
import org.springframework.jdbc.support.SQLExceptionTranslator;

@Configuration(proxyBeanMethods = false)
public class DatabaseConfig {

    /** PostgreSQL 的 lock_not_available，lock_timeout 到期時回傳。 */
    static final String LOCK_NOT_AVAILABLE = "55P03";

    /**
     * Spring 6 起預設不再讀 sql-error-codes.xml，lock_timeout（55P03）會變成 UncategorizedSQLException，
     * 被當成 500。這裡把它對應成 CannotAcquireLockException（TransientDataAccessException），
     * 與死鎖、敘述逾時一樣回 503 DB_TIMEOUT（規格書第 5 節）；其他錯誤照 Spring 預設翻譯。
     * Spring Boot 會把這個 bean 套用到自動設定的 JdbcTemplate（JdbcClient 也經由它）。
     */
    @Bean
    SQLExceptionTranslator sqlExceptionTranslator() {
        SQLExceptionTranslator defaults = new SQLExceptionSubclassTranslator();
        return (task, sql, ex) -> LOCK_NOT_AVAILABLE.equals(ex.getSQLState())
                ? new CannotAcquireLockException(task + "; " + ex.getMessage(), ex)
                : defaults.translate(task, sql, ex);
    }
}
