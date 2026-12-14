package com.example.sdlc;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.sql.Connection;

/**
 * 把"本机 H2 文件库 + 强杀进程"的落盘边界写进启动日志。
 *
 * 方案文档 28.6 实测过：H2 文件库在进程异常终止时恢复会丢最后一个未 clean-shutdown 的 chunk，
 * 表现为"响应里已有 auditId、独立事务也提交了，强杀后查库却是 0 行"。这不是代码能修的，
 * 但必须让运维在启动时就看见，而不是等追责时才发现。
 *
 * 只在写工具开启（也就是真的有审批/审计落库）时注册，避免只读部署被无关告警打扰。
 */
@Component
@ConditionalOnProperty(name = "app.agent.write.enabled", havingValue = "true")
public class H2DurabilityNotice implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(H2DurabilityNotice.class);

    private final JdbcTemplate jdbcTemplate;

    @Autowired
    public H2DurabilityNotice(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    @Override
    public void run(ApplicationArguments args) {
        DataSource ds = jdbcTemplate.getDataSource();
        if (ds == null) {
            return;
        }
        try (Connection connection = ds.getConnection()) {
            String url = connection.getMetaData().getURL();
            if (isH2FileUrl(url)) {
                log.warn("当前使用 H2 文件库（{}）且写工具已开启：进程被强杀时 H2 恢复会丢弃最后一批已提交写入，"
                                + "审批幂等与管理审计记录可能丢失。严谨的跨重启追责请改用外置数据库"
                                + "（DB_URL / DB_DRIVER / DB_USER / DB_PASSWORD，必要时 SQL_INIT_MODE=never 自行迁移 DDL），"
                                + "或走优雅停机。", url);
            }
        } catch (Exception e) {
            // 拿不到元数据只是少一条提示，不能让应用起不来
            log.debug("无法读取数据源 URL，跳过 H2 落盘边界提示: {}", e.getMessage());
        }
    }

    static boolean isH2FileUrl(String url) {
        return url != null && url.startsWith("jdbc:h2:file:");
    }
}
