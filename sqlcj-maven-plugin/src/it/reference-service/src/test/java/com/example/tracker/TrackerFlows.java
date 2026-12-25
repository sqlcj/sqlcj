package com.example.tracker;

import com.example.tracker.db.enums.MembershipRole;
import com.example.tracker.db.enums.TaskStatus;
import com.example.tracker.db.repositories.TrackerRepository;
import com.example.tracker.db.repositories.TrackerRepository.AssignTaskResult;
import com.example.tracker.db.repositories.TrackerRepository.ClaimHandleResult;
import com.example.tracker.db.repositories.TrackerRepository.CountOpenTasksByProjectResult;
import com.example.tracker.db.repositories.TrackerRepository.CountTasksByStatusResult;
import com.example.tracker.db.repositories.TrackerRepository.CreateOrganizationResult;
import com.example.tracker.db.repositories.TrackerRepository.CreateUserResult;
import com.example.tracker.db.repositories.TrackerRepository.GetRetentionPeriodResult;
import com.example.tracker.db.repositories.TrackerRepository.GetUserByEmailResult;
import com.example.tracker.db.repositories.TrackerRepository.GetUserByHandleResult;
import com.example.tracker.db.repositories.TrackerRepository.ListAssignedTasksResult;
import com.example.tracker.db.repositories.TrackerRepository.ListCommaJoinedTasksResult;
import com.example.tracker.db.repositories.TrackerRepository.ListMembersResult;
import com.example.tracker.db.repositories.TrackerRepository.ListNaturallyJoinedTasksResult;
import com.example.tracker.db.repositories.TrackerRepository.ListOrganizationProjectPairsResult;
import com.example.tracker.db.repositories.TrackerRepository.ListOrganizationTasksResult;
import com.example.tracker.db.repositories.TrackerRepository.ListPriorityLevelsResult;
import com.example.tracker.db.repositories.TrackerRepository.ListProjectMembersResult;
import com.example.tracker.db.repositories.TrackerRepository.ListProjectTaskCountsResult;
import com.example.tracker.db.repositories.TrackerRepository.ListProjectsAndTasksResult;
import com.example.tracker.db.repositories.TrackerRepository.ListProjectsWithLatestTaskResult;
import com.example.tracker.db.repositories.TrackerRepository.ListProjectsWithOpenTaskCountResult;
import com.example.tracker.db.repositories.TrackerRepository.ListProjectsWithTasksResult;
import com.example.tracker.db.repositories.TrackerRepository.ListProjectsWithTheirTasksResult;
import com.example.tracker.db.repositories.TrackerRepository.ListRecentTaskTitlesResult;
import com.example.tracker.db.repositories.TrackerRepository.ListTasksUncommentedByResult;
import com.example.tracker.db.repositories.TrackerRepository.ListTasksWithAssigneeResult;
import com.example.tracker.db.repositories.TrackerRepository.ListTasksWithLastCommentResult;
import com.example.tracker.db.repositories.TrackerRepository.ListTasksWithProjectResult;
import com.example.tracker.db.repositories.TrackerRepository.ListTasksWithRecentCommentsResult;
import com.example.tracker.db.repositories.TrackerRepository.ListUnfinishedTasksResult;
import com.example.tracker.db.repositories.TrackerRepository.ListVisibleProjectsResult;
import com.example.tracker.db.repositories.TrackerRepository.MoveTasksParams;
import com.example.tracker.db.repositories.TrackerRepository.RecordAuditEntriesParams;
import com.example.tracker.db.rows.AuditLog2026Row;
import com.example.tracker.db.rows.AuditLogArchiveRow;
import com.example.tracker.db.rows.CommentsRow;
import com.example.tracker.db.rows.ProjectsRow;
import com.example.tracker.db.rows.TasksRow;
import org.sqlcj.runtime.type.SqlInterval;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.OffsetDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Calls every query of the reference service and checks its result.
 *
 * <p>The flows run in order on a freshly migrated database, and each builds on
 * the rows the earlier ones committed. Before the first, the database holds the
 * organization and the user of V10.
 */
class TrackerFlows {

    /** An id no row has. */
    private static final Long MISSING = -1L;

    private static final OffsetDateTime AUDITED_AT = OffsetDateTime.parse("2026-06-01T09:30:00Z");

    private final TrackerTransactions transactions;
    private final DataSource dataSource;

    private Long organizationId;
    private Long graceId;
    private Long alanId;
    private Long barbaraId;
    private Long linId;

    /** The project with the tasks. */
    private ProjectsRow engine;

    /** A project without tasks, named as a task of the other one. */
    private ProjectsRow ship;

    private Long designId;
    private Long buildId;
    private Long shipId;

    TrackerFlows(TrackerTransactions transactions, DataSource dataSource) {
        this.transactions = transactions;
        this.dataSource = dataSource;
    }

    void run() throws SQLException {
        createOrganizationWithMembers();
        manageUsers();
        createProjects();
        createTasks();
        searchTasks();
        moveTasks();
        assignTasks();
        commentOnTasks();
        reportOnOrganization();
        reportOnWholeTables();
        rollBackAfterAnApplicationException();
        copyTasks();
        recordAudit();
        rollBackAFailedBatch();
    }

    private void createOrganizationWithMembers() {
        inTransaction(repository -> {
            CreateOrganizationResult organization = repository.createOrganization(
                "Analytical Engines",
                "{\"theme\": \"dark\"}"
            );

            assertEquals("Analytical Engines", organization.name());
            assertEquals("{\"theme\": \"dark\"}", organization.preferences());
            assertNotNull(organization.createdAt());

            organizationId = organization.id();

            CreateUserResult grace = repository.createUser(organizationId, "grace@example.com", "Grace Hopper");

            assertEquals(organizationId, grace.organizationId());
            assertEquals("Grace Hopper", grace.displayName());

            graceId = grace.id();
            alanId = repository.createUser(organizationId, "alan@example.com", "Alan Turing").id();
            barbaraId = repository.createUser(organizationId, "barbara@example.com", "Barbara Liskov").id();
        });

        inTransaction(repository -> {
            assertEquals(1, repository.addMember(organizationId, graceId, MembershipRole.MAINTAINER));

            assertEquals(1, repository.joinOrganization(organizationId, alanId));
            assertEquals(0, repository.joinOrganization(organizationId, alanId));

            assertEquals(1, repository.changeMemberRole(organizationId, alanId, MembershipRole.VIEWER));
            assertEquals(0, repository.changeMemberRole(organizationId, alanId, MembershipRole.VIEWER));

            // Alan is a member already.
            assertEquals(1, repository.addMembers(organizationId, List.of(alanId, barbaraId)));

            List<ListMembersResult> members = repository.listMembers(organizationId);

            assertEquals(
                List.of(graceId, alanId, barbaraId),
                members.stream().map(ListMembersResult::id).toList()
            );
            assertEquals(
                List.of("Grace Hopper", "Alan Turing", "Barbara Liskov"),
                members.stream().map(ListMembersResult::displayName).toList()
            );
            assertEquals(
                List.of(MembershipRole.MAINTAINER, MembershipRole.VIEWER, MembershipRole.MEMBER),
                members.stream().map(ListMembersResult::role).toList()
            );
        });

        inTransaction(repository -> {
            SqlInterval retentionPeriod = new SqlInterval(14, -3, 3_723_000_004L);

            assertEquals(1, repository.setRetentionPeriod(retentionPeriod, organizationId));
            assertEquals(
                Optional.of(new GetRetentionPeriodResult(organizationId, retentionPeriod)),
                repository.getRetentionPeriod(organizationId)
            );
            assertEquals(Optional.empty(), repository.getRetentionPeriod(MISSING));
        });
    }

    private void manageUsers() {
        inTransaction(repository -> {
            ClaimHandleResult lin = repository.claimHandle(organizationId, "lin@example.com", "lin", "Lin Shu")
                .orElseThrow();

            assertEquals("Lin Shu", lin.displayName());
            assertEquals(
                Optional.empty(),
                repository.claimHandle(organizationId, "other@example.com", "lin", "Lin Other")
            );

            linId = lin.id();

            assertEquals(
                Optional.of(new GetUserByHandleResult(linId, "lin@example.com", "lin", "Lin Shu")),
                repository.getUserByHandle(organizationId, "lin")
            );

            assertEquals(1, repository.recordLogin("192.0.2.7", linId));
            assertEquals(
                Optional.of(new GetUserByEmailResult(linId, "lin@example.com", "lin", "Lin Shu", "192.0.2.7")),
                repository.getUserByEmail("lin@example.com")
            );
            assertEquals(true, repository.isEmailRegistered("lin@example.com"));
        });

        inTransaction(repository -> {
            assertEquals(1, repository.softDeleteUser(linId));
            assertEquals(0, repository.softDeleteUser(linId));

            assertEquals(false, repository.isEmailRegistered("lin@example.com"));
            assertEquals(Optional.empty(), repository.getUserByHandle(organizationId, "lin"));
        });
    }

    private void createProjects() {
        inTransaction(repository -> {
            engine = repository.createProject(organizationId, "ENGINE", "Engine");
            ship = repository.createProject(organizationId, "SHIP", "Ship");
        });

        assertEquals(organizationId, engine.organizationId());
        assertEquals("ENGINE", engine.code());
        assertEquals("Engine", engine.name());

        // The transaction that created the project is committed.
        inTransaction(repository -> {
            assertEquals(Optional.of(engine), repository.getProject(engine.id()));
            assertEquals(Optional.empty(), repository.getProject(MISSING));

            assertEquals(
                List.of(
                    new ListVisibleProjectsResult(engine.id(), "ENGINE", "Engine"),
                    new ListVisibleProjectsResult(ship.id(), "SHIP", "Ship")
                ),
                repository.listVisibleProjects(graceId)
            );
            assertEquals(List.of(), repository.listVisibleProjects(linId));

            assertEquals(true, repository.tryLockProject(engine.id()).locked());
        });
    }

    private void createTasks() {
        inTransaction(repository -> {
            // The trigger trims the title.
            TasksRow design = repository.createTask(
                engine.id(),
                " Design ",
                TaskStatus.OPEN,
                (short) 3,
                List.of("core", "sql"),
                "{\"size\": 1}"
            );

            assertEquals(
                new TasksRow(
                    design.id(),
                    engine.id(),
                    "Design",
                    TaskStatus.OPEN,
                    (short) 3,
                    List.of("core", "sql"),
                    "{\"size\": 1}",
                    1,
                    null,
                    6,
                    design.createdAt(),
                    null
                ),
                design
            );

            assertEquals(2, repository.createTwoTasks(engine.id(), "Build", "Ship"));

            List<TasksRow> open = repository.listProjectTasks(engine.id(), List.of(TaskStatus.OPEN), 10);

            assertEquals(design, open.get(0));
            assertEquals(List.of("Design", "Build", "Ship"), titles(open));
            assertEquals(
                List.of("Design", "Build"),
                titles(repository.listProjectTasks(engine.id(), List.of(TaskStatus.OPEN), 2))
            );
            assertEquals(List.of(), repository.listProjectTasks(engine.id(), List.of(TaskStatus.DONE), 10));

            designId = design.id();
            buildId = open.get(1).id();
            shipId = open.get(2).id();

            assertEquals(
                List.of(
                    new ListOrganizationTasksResult(designId, "Design"),
                    new ListOrganizationTasksResult(buildId, "Build"),
                    new ListOrganizationTasksResult(shipId, "Ship")
                ),
                repository.listOrganizationTasks(organizationId)
            );
        });
    }

    private void searchTasks() {
        inTransaction(repository -> {
            assertEquals(
                List.of("Build", "Ship", "Design"),
                titles(repository.listTasksPage(engine.id(), "priority", 3, 0))
            );
            assertEquals(
                List.of("Design", "Ship"),
                titles(repository.listTasksPage(engine.id(), "title", 2, 1))
            );

            assertEquals(
                List.of("Build", "Design", "Ship"),
                titles(repository.searchTasks(engine.id(), null, null, null, null, "title", 10, 0))
            );
            assertEquals(3L, repository.countSearchedTasks(engine.id(), null, null, null, null));

            // The text matches Design as well, whose priority is 3.
            List<TaskStatus> open = List.of(TaskStatus.OPEN);

            assertEquals(
                List.of("Ship"),
                titles(repository.searchTasks(engine.id(), "s", open, null, (short) 2, "title", 10, 0))
            );
            assertEquals(1L, repository.countSearchedTasks(engine.id(), "s", open, null, (short) 2));
        });
    }

    private void moveTasks() {
        inTransaction(repository -> {
            assertEquals(1, repository.moveTask(TaskStatus.DOING, designId, 1));
            assertEquals(0, repository.moveTask(TaskStatus.DONE, designId, 1));

            // The version of the last element is stale by then.
            assertArrayEquals(
                new int[] {1, 1, 0},
                repository.moveTasks(
                    List.of(
                        new MoveTasksParams(TaskStatus.DOING, buildId, 1),
                        new MoveTasksParams(TaskStatus.DONE, shipId, 1),
                        new MoveTasksParams(TaskStatus.BLOCKED, shipId, 1)
                    )
                )
            );

            assertEquals(
                List.of(
                    new CountTasksByStatusResult(TaskStatus.DOING, 2L),
                    new CountTasksByStatusResult(TaskStatus.DONE, 1L)
                ),
                repository.countTasksByStatus(engine.id())
            );

            assertEquals(1, repository.moveTask(TaskStatus.OPEN, buildId, 2));
        });

        inTransaction(repository -> {
            assertEquals(Optional.of((short) 4), repository.deprioritizeTask((short) 2, shipId));
            assertEquals(Optional.empty(), repository.deprioritizeTask((short) 2, shipId));
        });
    }

    private void assignTasks() {
        inTransaction(repository -> {
            assertEquals(
                Optional.of(new AssignTaskResult(designId, 3)),
                repository.assignTask(graceId, designId, 2)
            );
            assertEquals(Optional.empty(), repository.assignTask(graceId, designId, 2));

            // Lin is deleted and no member.
            assertEquals(
                Optional.of(new AssignTaskResult(buildId, 4)),
                repository.assignTask(linId, buildId, 3)
            );

            assertEquals(
                List.of(new ListAssignedTasksResult(designId, "Design", MembershipRole.MAINTAINER)),
                repository.listAssignedTasks(engine.id())
            );
            assertEquals(
                List.of(
                    new ListTasksWithAssigneeResult(designId, "Design", "Grace Hopper"),
                    new ListTasksWithAssigneeResult(buildId, "Build", null),
                    new ListTasksWithAssigneeResult(shipId, "Ship", null)
                ),
                repository.listTasksWithAssignee(engine.id())
            );
        });
    }

    private void commentOnTasks() {
        // Two transactions, because now() is the start of one.
        CommentsRow first = transactions.inTransaction(
            repository -> repository.addComment(designId, graceId, "First.")
        );
        CommentsRow second = transactions.inTransaction(
            repository -> repository.addComment(designId, alanId, "Second.")
        );

        assertEquals(new CommentsRow(first.id(), designId, graceId, "First.", first.createdAt()), first);

        inTransaction(repository -> {
            assertEquals(
                List.of(
                    new ListTasksWithRecentCommentsResult(designId, 1L),
                    new ListTasksWithRecentCommentsResult(buildId, 0L),
                    new ListTasksWithRecentCommentsResult(shipId, 0L)
                ),
                repository.listTasksWithRecentComments(second.createdAt(), engine.id())
            );
            assertEquals(
                List.of(
                    new ListTasksUncommentedByResult(buildId, "Build"),
                    new ListTasksUncommentedByResult(shipId, "Ship")
                ),
                repository.listTasksUncommentedBy(engine.id(), graceId)
            );

            List<TasksRow> tasks = engineTasks(repository);

            assertEquals(
                List.of(
                    new ListTasksWithLastCommentResult(tasks.get(0), second.createdAt()),
                    new ListTasksWithLastCommentResult(tasks.get(1), null),
                    new ListTasksWithLastCommentResult(tasks.get(2), null)
                ),
                repository.listTasksWithLastComment(engine.id())
            );

            assertEquals(2, repository.deleteProjectComments(engine.id()));
            assertEquals(0, repository.deleteProjectComments(engine.id()));
        });
    }

    private void reportOnOrganization() {
        inTransaction(repository -> {
            assertEquals(
                List.of(new CountOpenTasksByProjectResult("ENGINE", 1L)),
                repository.countOpenTasksByProject((short) 1, organizationId)
            );
            assertEquals(
                List.of(
                    new ListProjectsWithOpenTaskCountResult(engine, 1L),
                    new ListProjectsWithOpenTaskCountResult(ship, 0L)
                ),
                repository.listProjectsWithOpenTaskCount(organizationId)
            );
            assertEquals(
                List.of(
                    new ListRecentTaskTitlesResult(buildId, "Build"),
                    new ListRecentTaskTitlesResult(shipId, "Ship")
                ),
                repository.listRecentTaskTitles(engine.id(), 2)
            );

            List<TasksRow> tasks = engineTasks(repository);

            assertEquals(
                List.of(
                    new ListTasksWithProjectResult(tasks.get(0), engine),
                    new ListTasksWithProjectResult(tasks.get(1), engine),
                    new ListTasksWithProjectResult(tasks.get(2), engine)
                ),
                repository.listTasksWithProject(organizationId)
            );
            assertEquals(
                List.of(
                    new ListProjectsWithTheirTasksResult(tasks.get(0), engine),
                    new ListProjectsWithTheirTasksResult(tasks.get(1), engine),
                    new ListProjectsWithTheirTasksResult(tasks.get(2), engine),
                    new ListProjectsWithTheirTasksResult(null, ship)
                ),
                repository.listProjectsWithTheirTasks(organizationId)
            );
        });
    }

    /** The queries without a condition, most of which state no order either. */
    private void reportOnWholeTables() throws SQLException {
        execute("REFRESH MATERIALIZED VIEW project_task_counts");

        inTransaction(repository -> {
            assertEquals(
                List.of(
                    new ListProjectTaskCountsResult(engine.id(), 3L),
                    new ListProjectTaskCountsResult(ship.id(), 0L)
                ),
                repository.listProjectTaskCounts()
            );

            assertSameRows(
                List.of("Engine", "Ship", "Design", "Build"),
                repository.listProjectAndTaskTitles()
            );
            assertSameRows(
                List.of("Engine", "Ship", "Design", "Build", "Ship"),
                repository.listEveryProjectAndTaskTitle()
            );
            assertSameRows(
                List.of(
                    new ListPriorityLevelsResult(1),
                    new ListPriorityLevelsResult(2),
                    new ListPriorityLevelsResult(3),
                    new ListPriorityLevelsResult(4),
                    new ListPriorityLevelsResult(5)
                ),
                repository.listPriorityLevels()
            );
            assertSameRows(
                List.of(
                    new ListProjectsWithTasksResult("Engine", "Design"),
                    new ListProjectsWithTasksResult("Engine", "Build"),
                    new ListProjectsWithTasksResult("Engine", "Ship"),
                    new ListProjectsWithTasksResult("Ship", null)
                ),
                repository.listProjectsWithTasks()
            );
            assertSameRows(
                List.of(
                    new ListProjectsAndTasksResult("Engine", "Design"),
                    new ListProjectsAndTasksResult("Engine", "Build"),
                    new ListProjectsAndTasksResult("Engine", "Ship"),
                    new ListProjectsAndTasksResult("Ship", null)
                ),
                repository.listProjectsAndTasks()
            );
            assertSameRows(
                List.of(
                    new ListOrganizationProjectPairsResult("Reference Industries", "Engine"),
                    new ListOrganizationProjectPairsResult("Reference Industries", "Ship"),
                    new ListOrganizationProjectPairsResult("Analytical Engines", "Engine"),
                    new ListOrganizationProjectPairsResult("Analytical Engines", "Ship")
                ),
                repository.listOrganizationProjectPairs()
            );
            assertSameRows(
                List.of(
                    new ListCommaJoinedTasksResult("Design", "Engine"),
                    new ListCommaJoinedTasksResult("Build", "Engine"),
                    new ListCommaJoinedTasksResult("Ship", "Engine")
                ),
                repository.listCommaJoinedTasks()
            );
            assertSameRows(
                List.of(
                    new ListNaturallyJoinedTasksResult("Design", "Engine"),
                    new ListNaturallyJoinedTasksResult("Build", "Engine"),
                    new ListNaturallyJoinedTasksResult("Ship", "Engine")
                ),
                repository.listNaturallyJoinedTasks()
            );
            assertSameRows(
                List.of(
                    new ListProjectMembersResult(organizationId, "Engine", graceId, MembershipRole.MAINTAINER),
                    new ListProjectMembersResult(organizationId, "Engine", alanId, MembershipRole.VIEWER),
                    new ListProjectMembersResult(organizationId, "Engine", barbaraId, MembershipRole.MEMBER),
                    new ListProjectMembersResult(organizationId, "Ship", graceId, MembershipRole.MAINTAINER),
                    new ListProjectMembersResult(organizationId, "Ship", alanId, MembershipRole.VIEWER),
                    new ListProjectMembersResult(organizationId, "Ship", barbaraId, MembershipRole.MEMBER)
                ),
                repository.listProjectMembers()
            );
            assertSameRows(
                List.of(new ListProjectsWithLatestTaskResult("Engine", "Ship")),
                repository.listProjectsWithLatestTask()
            );
        });
    }

    private void rollBackAfterAnApplicationException() {
        List<TasksRow> before = transactions.inTransaction(this::engineTasks);
        IllegalStateException failure = new IllegalStateException("the application's own");

        IllegalStateException thrown = assertThrows(
            IllegalStateException.class,
            () -> inTransaction(repository -> {
                assertEquals(1, repository.moveTask(TaskStatus.BLOCKED, designId, 3));

                throw failure;
            })
        );

        assertSame(failure, thrown);
        assertEquals(before, transactions.inTransaction(this::engineTasks));
    }

    private void copyTasks() {
        inTransaction(repository -> {
            // Build is the only open task.
            assertEquals(1, repository.copyOpenTasks(ship.id(), engine.id()));

            List<TasksRow> raised = repository.raiseProjectTaskPriority((short) 5, organizationId, "SHIP");

            assertEquals(1, raised.size());

            TasksRow copy = raised.get(0);

            assertEquals(ship.id(), copy.projectId());
            assertEquals("Build", copy.title());
            assertEquals((short) 5, copy.priority());

            assertEquals(
                List.of(
                    new ListUnfinishedTasksResult(designId, "Design", (short) 3),
                    new ListUnfinishedTasksResult(buildId, "Build", (short) 1),
                    new ListUnfinishedTasksResult(copy.id(), "Build", (short) 5)
                ),
                repository.listUnfinishedTasks()
            );
        });
    }

    private void recordAudit() throws SQLException {
        UUID requestId = UUID.fromString("7d444840-9dc0-11d1-b245-5ffdce74fad2");
        Long lastId = transactions.inTransaction(repository -> {
            Long id = repository.nextAuditId().nextId();

            assertNotNull(id);
            assertEquals(id + 1, repository.nextAuditId().nextId());

            return id + 1;
        });

        inTransaction(repository -> {
            assertEquals(
                1,
                repository.recordAudit(AUDITED_AT, graceId, "task.moved", "{\"to\": \"doing\"}", requestId)
            );
            assertArrayEquals(
                new int[] {1, 1},
                repository.recordAuditEntries(
                    List.of(
                        new RecordAuditEntriesParams(AUDITED_AT, alanId, "task.read", "{}", requestId),
                        new RecordAuditEntriesParams(AUDITED_AT, null, "task.purged", null, null)
                    )
                )
            );
        });

        execute(
            "INSERT INTO audit_log_archive (id, occurred_at, actor_id, action, detail)"
                + " SELECT id, occurred_at, actor_id, action, detail FROM audit_log"
        );

        inTransaction(repository -> {
            assertEquals(
                List.of(
                    new AuditLog2026Row(
                        lastId + 1, AUDITED_AT, graceId, "task.moved", "{\"to\": \"doing\"}", requestId
                    ),
                    new AuditLog2026Row(lastId + 2, AUDITED_AT, alanId, "task.read", "{}", requestId),
                    new AuditLog2026Row(lastId + 3, AUDITED_AT, null, "task.purged", null, null)
                ),
                repository.listAudit2026()
            );
            assertEquals(
                List.of(
                    new AuditLogArchiveRow(
                        lastId + 1, AUDITED_AT, graceId, "task.moved", "{\"to\": \"doing\"}"
                    ),
                    new AuditLogArchiveRow(lastId + 2, AUDITED_AT, alanId, "task.read", "{}"),
                    new AuditLogArchiveRow(lastId + 3, AUDITED_AT, null, "task.purged", null)
                ),
                repository.listArchivedAudit()
            );
        });
    }

    /**
     * The failure is sqlcj's exception in plain Java and Spring's in Spring
     * Boot. Both name the query and carry the driver's exception.
     */
    private void rollBackAFailedBatch() {
        List<AuditLog2026Row> before = transactions.inTransaction(TrackerRepository::listAudit2026);

        RuntimeException failure = assertThrows(
            RuntimeException.class,
            () -> inTransaction(
                repository -> repository.recordAuditEntries(
                    List.of(
                        new RecordAuditEntriesParams(AUDITED_AT, graceId, "batch.valid", "{}", null),
                        new RecordAuditEntriesParams(AUDITED_AT, graceId, "batch.invalid", "{", null)
                    )
                )
            )
        );

        assertTrue(failure.getMessage().contains("RecordAuditEntries"), failure.getMessage());
        assertEquals("22P02", assertInstanceOf(SQLException.class, failure.getCause()).getSQLState());
        assertEquals(before, transactions.inTransaction(TrackerRepository::listAudit2026));
    }

    private void inTransaction(Consumer<TrackerRepository> work) {
        transactions.inTransaction(repository -> {
            work.accept(repository);

            return null;
        });
    }

    /** Runs a statement that is no query of the service. */
    private void execute(String sql) throws SQLException {
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    /** Every task of the engine project by id, because no sort key matches. */
    private List<TasksRow> engineTasks(TrackerRepository repository) {
        return repository.listTasksPage(engine.id(), "none", 10, 0);
    }

    private static List<String> titles(List<TasksRow> tasks) {
        return tasks.stream().map(TasksRow::title).toList();
    }

    /** Compares the rows of a query without an ORDER BY, duplicates included. */
    private static <T> void assertSameRows(List<T> expected, List<T> actual) {
        assertEquals(occurrences(expected), occurrences(actual));
    }

    private static <T> Map<T, Integer> occurrences(List<T> rows) {
        Map<T, Integer> occurrences = new HashMap<>();

        rows.forEach(row -> occurrences.merge(row, 1, Integer::sum));

        return occurrences;
    }
}
