package tech.zephon.oim.tester;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Arrays;
import java.util.Hashtable;
import java.util.Properties;
import java.util.concurrent.TimeUnit;
import oracle.iam.platform.OIMClient;
import oracle.iam.scheduler.api.SchedulerService;
import oracle.iam.scheduler.exception.NoJobHistoryFoundException;
import oracle.iam.scheduler.vo.JobHistory;

public final class OimTester {
    private static final String CURRENT_SCHEMA = "select sys_context('USERENV', 'CURRENT_SCHEMA') from dual";
    private static final String SNAPSHOT = "select snapshot_id from OKTA_GROUP_SNAPSHOT where it_resource_key = ?";
    private static final String PENDING = "select count(*) from OKTA_GROUP_RECON_PENDING where it_resource_key = ?";
    private final Properties config;

    private OimTester(Properties config) {
        this.config = config;
    }

    public static void main(String[] args) {
        if (args.length == 0 || (args.length == 1 && "--help".equals(args[0]))) {
            usage();
            return;
        }

        try {
            if (args.length < 3 || !"--config".equals(args[0])) {
                throw new IllegalArgumentException("Expected --config <file> followed by a command.");
            }
            String command = args[2];
            boolean namedJob = "job-status".equals(command) || "run-job".equals(command);
            if (args.length != (namedJob ? 4 : 3) || (namedJob && args[3].trim().isEmpty())) {
                throw new IllegalArgumentException("Incorrect arguments for " + command + ".");
            }
            Properties config = new Properties();
            try (InputStream input = Files.newInputStream(Paths.get(args[1]))) {
                config.load(input);
            }
            new OimTester(config).run(command, namedJob ? args[3] : null);
            System.exit(0);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            System.err.println("Interrupted while waiting for OIM.");
            System.exit(1);
        } catch (Exception | LinkageError e) {
            System.err.println(e.getClass().getSimpleName() + ": " + e.getMessage());
            System.exit(1);
        }
    }

    private void run(String command, String jobName) throws Exception {
        switch (command) {
            case "db-check":
                checkDatabase();
                return;
            case "recon-status":
                long resource = resourceKey();
                try (Connection database = openDatabase()) {
                    Long snapshot = readResourceValue(database, SNAPSHOT, resource);
                    long pending = readResourceValue(database, PENDING, resource);
                    System.out.printf("IT resource %d snapshot=%s pending users=%d%n",
                            resource, snapshot == null ? "none" : snapshot.toString(), pending);
                }
                return;
            case "oim-check":
            case "job-status":
            case "run-job":
            case "run-full-recon":
            case "run-group-recon":
                useScheduler(command, jobName);
                return;
            default:
                throw new IllegalArgumentException("Unknown command: " + command);
        }
    }

    private void checkDatabase() throws Exception {
        try (Connection connection = openDatabase();
             Statement statement = connection.createStatement()) {
            statement.setQueryTimeout(10);
            try (ResultSet result = statement.executeQuery(CURRENT_SCHEMA)) {
                if (!result.next()) {
                    throw new IllegalStateException("Oracle did not return the current schema.");
                }
                System.out.println("JDBC connection succeeded. Current schema: " + result.getString(1));
            }
        }
    }

    private Connection openDatabase() throws Exception {
        Properties jdbc = new Properties();
        jdbc.setProperty("user", required("jdbc.user"));
        jdbc.setProperty("password", password("OIM_DB_PASSWORD"));
        jdbc.setProperty("oracle.net.CONNECT_TIMEOUT", "10000");
        jdbc.setProperty("oracle.jdbc.ReadTimeout", "15000");
        return DriverManager.getConnection(required("jdbc.url"), jdbc);
    }

    private void useScheduler(String command, String jobName) throws Exception {
        System.setProperty("APPSERVER_TYPE", "wls");
        System.setProperty("XL.HomeDir", required("oim.clientHome"));
        System.setProperty("java.security.auth.login.config", required("oim.loginConfig"));
        Hashtable<String, String> environment = new Hashtable<>();
        environment.put(OIMClient.JAVA_NAMING_FACTORY_INITIAL, OIMClient.WLS_CONTEXT_FACTORY);
        environment.put(OIMClient.JAVA_NAMING_PROVIDER_URL, required("oim.url"));
        String user = required("oim.user");
        char[] secret = password("OIM_API_PASSWORD").toCharArray();
        OIMClient client = new OIMClient(environment);
        boolean loggedIn = false;
        try {
            client.login(user, secret);
            loggedIn = true;
            SchedulerService scheduler = client.getService(SchedulerService.class);
            if (scheduler == null) {
                throw new IllegalStateException("OIM did not provide SchedulerService.");
            }
            if ("oim-check".equals(command)) {
                System.out.println("OIM login succeeded. Scheduler service status: " + scheduler.getStatus());
                return;
            }
            if ("run-full-recon".equals(command) || "run-group-recon".equals(command)) {
                runReconciliation(scheduler, "run-group-recon".equals(command));
                return;
            }
            requireJob(scheduler, jobName);
            JobHistory prior = latestHistory(scheduler, jobName);
            if ("job-status".equals(command)) {
                if (prior == null) {
                    System.out.println(jobName + " has no scheduler history.");
                } else {
                    printHistory(jobName, prior);
                }
            } else {
                runJob(scheduler, jobName, prior);
            }
        } finally {
            try {
                if (loggedIn) {
                    client.logout();
                }
            } finally {
                // OIM reuses the login credentials when opening service connections.
                Arrays.fill(secret, '\0');
            }
        }
    }

    private void runReconciliation(SchedulerService scheduler, boolean groupChange) throws Exception {
        String loader = required("recon.groupLoadJob");
        String recon = required(groupChange ? "recon.groupChangeJob" : "recon.fullAccountJob");
        long resource = resourceKey();
        if (loader.equals(recon)) {
            throw new IllegalArgumentException("Configure two distinct job names.");
        }

        requireJob(scheduler, loader);
        requireJob(scheduler, recon);
        try (Connection database = openDatabase()) {
            Long priorSnapshot = readResourceValue(database, SNAPSHOT, resource);
            readResourceValue(database, PENDING, resource);
            runJob(scheduler, loader, latestHistory(scheduler, loader));

            Long snapshot = readResourceValue(database, SNAPSHOT, resource);
            if (snapshot == null || snapshot.equals(priorSnapshot)) {
                throw new IllegalStateException(loader + " did not publish a new snapshot for IT resource " + resource);
            }
            long pending = readResourceValue(database, PENDING, resource);
            System.out.printf("IT resource %d published snapshot %d with %d pending users.%n",
                    resource, snapshot, pending);

            runJob(scheduler, recon, latestHistory(scheduler, recon));
            if (groupChange) {
                long remaining = readResourceValue(database, PENDING, resource);
                if (remaining != 0) {
                    throw new IllegalStateException(remaining + " users remain in the group reconciliation queue.");
                }
                System.out.println("Verified the group reconciliation queue is empty for IT resource " + resource + ".");
            }
            System.out.println("Scheduler workflow completed. Check applied OIM account and group rows separately.");
        }
    }

    private long resourceKey() {
        long key = Long.parseLong(required("recon.itResourceKey"));
        if (key <= 0) {
            throw new IllegalArgumentException("recon.itResourceKey must be positive.");
        }
        return key;
    }

    private static Long readResourceValue(Connection database, String sql, long resource) throws Exception {
        try (PreparedStatement statement = database.prepareStatement(sql)) {
            statement.setLong(1, resource);
            statement.setQueryTimeout(10);
            try (ResultSet rows = statement.executeQuery()) {
                if (!rows.next()) {
                    return null;
                }
                long value = rows.getLong(1);
                return rows.wasNull() ? null : value;
            }
        }
    }

    private static void requireJob(SchedulerService scheduler, String jobName) throws Exception {
        if (scheduler.getJobDetail(jobName) == null) {
            throw new IllegalArgumentException("Scheduled job not found: " + jobName);
        }
    }

    private void runJob(SchedulerService scheduler, String jobName, JobHistory prior) throws Exception {
        int pollSeconds = positiveSeconds("scheduler.pollSeconds", "5");
        int timeoutSeconds = positiveSeconds("scheduler.timeoutSeconds", "600");
        if (prior != null && active(prior.getStatus())) {
            throw new IllegalStateException("Scheduled job already running: " + jobName);
        }
        Double priorId = prior == null ? null : prior.getId();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds);
        scheduler.triggerNow(jobName);
        System.out.println("Triggered " + jobName);
        Double runId = null;
        String previousStatus = null;
        while (deadline - System.nanoTime() > 0) {
            JobHistory history = runId == null
                    ? latestHistory(scheduler, jobName) : scheduler.getHistoryOfJob(runId.longValue());
            if (history != null && history.getId() != null && !history.getId().equals(priorId)) {
                runId = history.getId();
                String status = history.getStatus();
                if (status != null && !status.equals(previousStatus)) {
                    printHistory(jobName, history);
                    previousStatus = status;
                    if ("2".equals(status)) {
                        return;
                    }
                    if (!active(status)) {
                        throw new IllegalStateException(jobName + " failed with scheduler status " + status);
                    }
                }
            }
            long remaining = deadline - System.nanoTime();
            if (remaining > 0) {
                TimeUnit.NANOSECONDS.sleep(Math.min(remaining, TimeUnit.SECONDS.toNanos(pollSeconds)));
            }
        }
        throw new IllegalStateException("Timed out waiting for " + jobName
                + (runId == null ? " to produce new scheduler history." : " history " + runId + " to finish."));
    }

    private static JobHistory latestHistory(SchedulerService scheduler, String jobName) throws Exception {
        try {
            return scheduler.getLastHistoryOfJob(jobName);
        } catch (NoJobHistoryFoundException e) {
            return null;
        }
    }

    private static boolean active(String status) {
        return "1".equals(status) || "5".equals(status);
    }

    private static void printHistory(String jobName, JobHistory history) {
        System.out.printf("%s history %s status=%s%n", jobName, history.getId(), history.getStatus());
    }

    private int positiveSeconds(String name, String defaultValue) {
        int value = Integer.parseInt(config.getProperty(name, defaultValue).trim());
        if (value < 1) {
            throw new IllegalArgumentException(name + " must be positive.");
        }
        return value;
    }

    private String required(String name) {
        String value = config.getProperty(name, "").trim();
        if (value.isEmpty()) {
            throw new IllegalArgumentException("Missing config property: " + name);
        }
        return value;
    }

    private static String password(String variable) {
        String value = System.getenv(variable);
        if (value == null || value.isEmpty()) {
            throw new IllegalArgumentException("Missing environment variable: " + variable);
        }
        return value;
    }

    private static void usage() {
        System.out.println("OIMTester --config <file> <oim-check | db-check | job-status <name> | run-job <name>"
                + " | recon-status | run-full-recon | run-group-recon>");
    }
}
