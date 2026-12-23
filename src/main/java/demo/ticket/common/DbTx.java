package demo.ticket.common;

import demo.ticket.config.DemoProperties;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 規格書第 5 節的寫入交易：READ COMMITTED、整體時限（Spring 交易 timeout），
 * 並在交易開頭以 SET LOCAL 設定 lock_timeout 與 statement_timeout。
 */
@Component
public class DbTx {

    private final JdbcClient jdbc;
    private final TransactionTemplate template;
    private final String lockTimeoutMillis;
    private final String statementTimeoutMillis;

    public DbTx(JdbcClient jdbc, PlatformTransactionManager transactionManager, DemoProperties properties) {
        this.jdbc = jdbc;
        this.template = new TransactionTemplate(transactionManager);
        // 各敘述的剩餘時間會自動縮短，整筆交易不會超過這個時限
        this.template.setTimeout(Math.toIntExact(Math.max(1, properties.reservation().txTimeout().toSeconds())));
        this.lockTimeoutMillis = Long.toString(properties.db().lockTimeout().toMillis());
        this.statementTimeoutMillis = Long.toString(properties.db().statementTimeout().toMillis());
    }

    public <T> T execute(TransactionCallback<T> callback) {
        return template.execute(status -> {
            jdbc.sql("SELECT set_config('lock_timeout', :lock, true), set_config('statement_timeout', :stmt, true)")
                    .param("lock", lockTimeoutMillis)
                    .param("stmt", statementTimeoutMillis)
                    .query()
                    .listOfRows();
            return callback.doInTransaction(status);
        });
    }
}
