package io.github.gagankashyap2.clinic.audit;

import java.nio.file.Path;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * {@code reanchor}: an operator's deliberate acceptance of the log as it is, after the head file was
 * lost or moved aside. It refuses to replace a head file and refuses a chain that is not consistent in
 * itself. It cannot tell whether entries were cut off the end; only the old head could.
 */
public class ReanchorCommand implements ApplicationRunner {

    private static final Logger LOG = LoggerFactory.getLogger(ReanchorCommand.class);

    private final Environment environment;

    ReanchorCommand(Environment environment) {
        this.environment = environment;
    }

    @Override
    public void run(ApplicationArguments arguments) {
        var dataSource = new DriverManagerDataSource(environment.getRequiredProperty("spring.datasource.url"),
                environment.getRequiredProperty("spring.datasource.username"),
                environment.getRequiredProperty("spring.datasource.password"));
        long entries = reanchor(dataSource, Path.of(environment.getRequiredProperty("clinic.audit.head-file")));
        LOG.info("The audit head is anchored again after {} consistent entries", entries);
    }

    static long reanchor(DataSource dataSource, Path headFile) {
        var transactions = new DataSourceTransactionManager(dataSource);
        var sql = JdbcClient.create(dataSource);
        var head = new AuditHead(headFile);
        if (head.read().isPresent()) {
            throw new IllegalStateException(
                    "A head file exists. It is evidence: move it aside and keep it before anchoring again");
        }
        long entries = new TransactionTemplate(transactions).execute(status -> {
            // No application instance can append between the check and the new head.
            sql.sql(AuditLog.LOCK).query(Integer.class).single();
            AuditVerifier.Result chain = new AuditVerifier(sql).checkChain(null);
            if (!chain.valid()) {
                throw new IllegalStateException("The audit log is not consistent: " + chain.problem()
                        + " at sequence " + chain.sequence() + ". Restore it from a backup");
            }
            byte[] hash = sql.sql("select hash from audit_log order by sequence desc limit 1")
                    .query((row, number) -> row.getBytes("hash"))
                    .optional()
                    .orElse(AuditHead.Link.START.hash());
            head.advance(new AuditHead.Link(chain.entries(), hash));
            return chain.entries();
        });
        // Leaves the re-anchoring itself in the chain.
        new AuditLog(sql, transactions, head, () -> {
        }).record(AuditAction.AUDIT_REANCHOR, AuditOutcome.SUCCEEDED, null, null);
        return entries;
    }
}
