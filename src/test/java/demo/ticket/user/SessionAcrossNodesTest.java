package demo.ticket.user;

import demo.ticket.TicketApplication;
import demo.ticket.support.TestDatabase;
import demo.ticket.support.TestHttpClient;
import demo.ticket.support.TestHttpClient.Response;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 同一個資料庫上啟動兩個節點：在節點 A 登入，同一組 cookie 打到節點 B 仍是登入狀態。
 * 證明 session 存在 DB，不依賴 sticky session（規格書第 2 節、企劃書 §13.2）。
 */
class SessionAcrossNodesTest {

    private static ConfigurableApplicationContext nodeA;
    private static ConfigurableApplicationContext nodeB;

    @BeforeAll
    static void startTwoNodes() {
        nodeA = startNode("node-a");
        nodeB = startNode("node-b");
    }

    @AfterAll
    static void stopNodes() {
        if (nodeA != null) {
            nodeA.close();
        }
        if (nodeB != null) {
            nodeB.close();
        }
    }

    @Test
    void sessionCreatedOnOneNodeWorksOnAnother() {
        TestHttpClient onA = new TestHttpClient(baseUrl(nodeA));
        TestHttpClient onB = new TestHttpClient(baseUrl(nodeB), onA);

        Response login = onA.postJson("/api/login", "{\"username\":\"admin\",\"password\":\"admin-pass-123\"}");
        assertThat(login.status()).isEqualTo(200);
        assertThat(login.header("X-Node-Id")).isEqualTo("node-a");

        Response me = onB.get("/api/me");
        assertThat(me.status()).isEqualTo(200);
        assertThat(me.header("X-Node-Id")).isEqualTo("node-b");
        assertThat(me.json()).containsEntry("username", "admin");

        // 在 B 登出後，A 也不再認得這個 session
        assertThat(onB.postJson("/api/logout", null).status()).isEqualTo(204);
        assertThat(onA.get("/api/me").status()).isEqualTo(401);
    }

    /** 用命令列參數傳設定，優先序才會高過 application.yml。 */
    private static ConfigurableApplicationContext startNode(String nodeId) {
        return new SpringApplicationBuilder(TicketApplication.class).run(
                "--server.port=0",
                "--spring.profiles.active=test",
                "--spring.datasource.url=" + TestDatabase.POSTGRES.getJdbcUrl(),
                "--spring.datasource.username=" + TestDatabase.POSTGRES.getUsername(),
                "--spring.datasource.password=" + TestDatabase.POSTGRES.getPassword(),
                "--demo.node-id=" + nodeId);
    }

    private static String baseUrl(ConfigurableApplicationContext context) {
        return "http://localhost:" + context.getEnvironment().getProperty("local.server.port");
    }
}
