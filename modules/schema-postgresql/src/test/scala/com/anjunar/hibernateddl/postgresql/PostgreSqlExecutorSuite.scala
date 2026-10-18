package com.anjunar.hibernateddl.postgresql

import com.anjunar.hibernateddl.core.*
import com.anjunar.hibernateddl.executor.*
import java.util.concurrent.{Callable, CountDownLatch, Executors, TimeUnit}
import javax.sql.DataSource
import scala.util.Using
import java.sql.SQLException

class PostgreSqlExecutorSuite extends TestPostgres:
  private val executor = new JdbcMigrationExecutor(PostgreSqlMigrationBackend)

  private val login = ColumnModel(SchemaId("USER_LOGIN"), SqlIdentifier("username"), SqlType.Varchar(100), false)
  private val users =
    TableModel(SchemaId("USER"), QualifiedName(SqlIdentifier("users"), Some(SqlIdentifier("public"))), Vector(login))
  private val renamed = users.copy(
    name = users.name.copy(name = SqlIdentifier("accounts")),
    columns = Vector(login.copy(name = SqlIdentifier("login_name")))
  )
  private val initial = SchemaModel(Vector(users))
  private val target = SchemaModel(Vector(renamed))

  /** The first server start creates the users table; the fixture then adds a row. */
  private def fixture(ds: DataSource, model: SchemaModel = initial): Unit =
    assertEquals(executor.migrate(ds, model), MigrationResult(1, MigrationStatus.Applied, model.tables.size))
    execute(ds, "INSERT INTO public.users(username) VALUES ('patrick')")

  private def noHistory(ds: DataSource): Unit =
    assertEquals(scalar(ds, "SELECT to_regclass('__hibernate_ddl.schema_history') IS NULL"), "t")

  private def revisions(ds: DataSource): String =
    scalar(ds, "SELECT count(*) FROM __hibernate_ddl.schema_history")

  test("the first start creates tables and stores the applied model; restarting changes nothing") {
    withDatabase { ds =>
      fixture(ds)
      assertEquals(scalar(ds, "SELECT username FROM public.users"), "patrick")
      assertEquals(executor.migrate(ds, initial), MigrationResult(1, MigrationStatus.AlreadyApplied, 0))
      assertEquals(revisions(ds), "1")
      assertEquals(
        scalar(ds, "SELECT model #>> '{tables,0,columns,0,name}' FROM __hibernate_ddl.schema_history"),
        "username"
      )
      assertEquals(
        scalar(ds, "SELECT statements[1] FROM __hibernate_ddl.schema_history"),
        "CREATE TABLE \"public\".\"users\" (\"username\" varchar(100) NOT NULL);"
      )
    }
  }

  test("a later start renames table and column against the stored model and keeps data and history") {
    withDatabase { ds =>
      fixture(ds)
      assertEquals(executor.migrate(ds, target), MigrationResult(2, MigrationStatus.Applied, 2))
      assertEquals(scalar(ds, "SELECT login_name FROM public.accounts"), "patrick")
      assertEquals(
        scalar(ds, "SELECT string_agg(revision::text, ',' ORDER BY revision) FROM __hibernate_ddl.schema_history"),
        "1,2"
      )
      assertEquals(executor.migrate(ds, target).status, MigrationStatus.AlreadyApplied)
      assertEquals(revisions(ds), "2")
    }
  }

  test("a server that skipped releases applies every change at once and keeps the data") {
    withDatabase { ds =>
      fixture(ds)
      val biography = ColumnModel(SchemaId("USER_BIO"), SqlIdentifier("biography"), SqlType.Text)
      val latest =
        SchemaModel(Vector(renamed.copy(columns = Vector(login.copy(name = SqlIdentifier("handle")), biography))))
      assertEquals(executor.migrate(ds, latest), MigrationResult(2, MigrationStatus.Applied, 3))
      assertEquals(scalar(ds, "SELECT handle FROM public.accounts WHERE biography IS NULL"), "patrick")
    }
  }

  test("an older server cannot start after a newer migration and leaves the schema untouched") {
    withDatabase { ds =>
      fixture(ds)
      executor.migrate(ds, target)
      val error = intercept[MigrationException](executor.migrate(ds, initial))
      assertEquals(error.state, FailureState.RolledBack)
      assert(error.getMessage.contains("older schema"), error.getMessage)
      assertEquals(scalar(ds, "SELECT login_name FROM public.accounts"), "patrick")
      assertEquals(revisions(ds), "2")
    }
  }

  test("a required column for existing rows without a backfill rolls back together with its addition") {
    withDatabase { ds =>
      fixture(ds)
      val required = ColumnModel(SchemaId("USER_BIO"), SqlIdentifier("biography"), SqlType.Text, false)
      val unsafe = SchemaModel(Vector(users.copy(columns = users.columns :+ required)))
      assert(intercept[MigrationException](executor.migrate(ds, unsafe)).getMessage.contains("backfill"))
      assertEquals(scalar(ds, "SELECT username FROM public.users"), "patrick")
      assertEquals(
        scalar(
          ds,
          "SELECT to_regclass('public.users') IS NOT NULL AND NOT EXISTS (SELECT 1 FROM pg_attribute " +
            "WHERE attrelid = 'public.users'::regclass AND attname = 'biography')"
        ),
        "t"
      )
      assertEquals(revisions(ds), "1")
    }
  }

  test("tables that already exist without history are not adopted") {
    withDatabase { ds =>
      execute(ds, "CREATE TABLE public.users (username varchar(100) NOT NULL)")
      assertEquals(intercept[MigrationException](executor.migrate(ds, initial)).state, FailureState.RolledBack)
      noHistory(ds)
    }
  }

  test("database drift aborts before the rename and rolls back") {
    withDatabase { ds =>
      fixture(ds)
      execute(ds, "ALTER TABLE public.users ADD COLUMN unexpected text")
      val error = intercept[MigrationException](executor.migrate(ds, target))
      assertEquals(error.state, FailureState.RolledBack)
      assert(error.getMessage.contains("Previous schema does not match database"), error.getMessage)
      assertEquals(scalar(ds, "SELECT username FROM public.users"), "patrick")
      assertEquals(revisions(ds), "1")
    }
  }

  test("a later DDL failure rolls back earlier DDL and history atomically") {
    withDatabase { ds =>
      val other = TableModel(
        SchemaId("Z_OTHER"),
        QualifiedName(SqlIdentifier("z_other"), Some(SqlIdentifier("public"))),
        Vector(ColumnModel(SchemaId("Z_VALUE"), SqlIdentifier("value"), SqlType.Text))
      )
      fixture(ds, SchemaModel(Vector(users, other)))
      execute(ds, "CREATE SEQUENCE public.occupied")
      val failure = SchemaModel(Vector(renamed, other.copy(name = other.name.copy(name = SqlIdentifier("occupied")))))
      assertEquals(intercept[MigrationException](executor.migrate(ds, failure)).state, FailureState.RolledBack)
      assertEquals(scalar(ds, "SELECT username FROM public.users"), "patrick")
      assertEquals(scalar(ds, "SELECT to_regclass('public.accounts') IS NULL"), "t")
      assertEquals(revisions(ds), "1")
    }
  }

  test("two concurrent server starts apply a migration exactly once") {
    withDatabase { ds =>
      fixture(ds)
      val pool = Executors.newFixedThreadPool(2)
      val start = new CountDownLatch(1)
      try
        val runs = Vector.fill(2)(pool.submit(new Callable[MigrationResult]:
          def call(): MigrationResult =
            start.await()
            executor.migrate(ds, target)))
        start.countDown()
        val statuses = runs.map(_.get(15, TimeUnit.SECONDS).status).toSet
        assertEquals(statuses, Set(MigrationStatus.Applied, MigrationStatus.AlreadyApplied))
        assertEquals(revisions(ds), "2")
      finally
        pool.shutdownNow()
        pool.awaitTermination(5, TimeUnit.SECONDS)
    }
  }

  test("a competing migration lock times out without changing the schema") {
    withDatabase { ds =>
      fixture(ds)
      Using.resource(ds.getConnection) { blocker =>
        blocker.setAutoCommit(false)
        try
          PostgreSqlMigrationBackend.acquireLock(blocker, ExecutionOptions())
          val impatient = new JdbcMigrationExecutor(
            PostgreSqlMigrationBackend,
            ExecutionOptions(lockTimeoutMillis = 100, statementTimeoutMillis = 2000)
          )
          assertEquals(intercept[MigrationException](impatient.migrate(ds, target)).state, FailureState.RolledBack)
        finally blocker.rollback()
      }
      assertEquals(scalar(ds, "SELECT username FROM public.users"), "patrick")
      assertEquals(revisions(ds), "1")
      assertEquals(executor.migrate(ds, target).status, MigrationStatus.Applied)
    }
  }

  test("checking an applied schema lets a running application keep writing; a migration waits for it") {
    withDatabase { ds =>
      fixture(ds)
      val impatient = new JdbcMigrationExecutor(
        PostgreSqlMigrationBackend,
        ExecutionOptions(lockTimeoutMillis = 200, statementTimeoutMillis = 2000)
      )
      Using.resource(ds.getConnection) { application =>
        application.setAutoCommit(false)
        try
          Using.resource(application.createStatement())(_.execute("INSERT INTO public.users VALUES ('ada')"))
          assertEquals(impatient.migrate(ds, initial), MigrationResult(1, MigrationStatus.AlreadyApplied, 0))
          Using.resource(application.createStatement())(_.execute("INSERT INTO public.users VALUES ('grace')"))
          assertEquals(intercept[MigrationException](impatient.migrate(ds, target)).state, FailureState.RolledBack)
        finally application.commit()
      }
      assertEquals(scalar(ds, "SELECT count(*) FROM public.users"), "3")
      assertEquals(impatient.migrate(ds, target).status, MigrationStatus.Applied)
    }
  }

  test("a column becomes required when no row holds NULL, and optional again") {
    val nick = ColumnModel(SchemaId("USER_NICK"), SqlIdentifier("nick"), SqlType.Text)
    def withNick(nullable: Boolean) =
      SchemaModel(Vector(users.copy(columns = Vector(login, nick.copy(nullable = nullable)))))
    def nickColumns(ds: DataSource) =
      scalar(ds, "SELECT count(*) FROM pg_attribute WHERE attrelid = 'public.users'::regclass AND attname = 'nick'")
    withDatabase { ds =>
      fixture(ds)
      val refused = intercept[MigrationException](executor.migrate(ds, withNick(false)))
      assertEquals(refused.state, FailureState.RolledBack)
      assert(
        refused.getMessage.contains("Column 'USER_NICK' (public.users.nick) becomes required, but 1 row holds NULL"),
        refused.getMessage
      )
      assertEquals(nickColumns(ds), "0")
      assertEquals(executor.migrate(ds, withNick(true)).revision, 2L)
      execute(ds, "UPDATE public.users SET nick = 'pat'")
      assertEquals(executor.migrate(ds, withNick(false)), MigrationResult(3, MigrationStatus.Applied, 1))
      intercept[SQLException](execute(ds, "INSERT INTO public.users VALUES ('ada', NULL)"))
      val loosen =
        new JdbcMigrationExecutor(PostgreSqlMigrationBackend, ExecutionOptions(approvals = Set(Approval.Revert(2))))
      assertEquals(loosen.migrate(ds, withNick(true)), MigrationResult(4, MigrationStatus.Applied, 1))
      execute(ds, "INSERT INTO public.users VALUES ('ada', NULL)")
    }
    withDatabase { ds =>
      assertEquals(executor.migrate(ds, initial).status, MigrationStatus.Applied)
      assertEquals(executor.migrate(ds, withNick(false)), MigrationResult(2, MigrationStatus.Applied, 2))
      assertEquals(
        scalar(
          ds,
          "SELECT attnotnull FROM pg_attribute WHERE attrelid = 'public.users'::regclass AND attname = 'nick'"
        ),
        "t"
      )
    }
  }

  test("an unchanged model still rejects database drift") {
    withDatabase { ds =>
      fixture(ds)
      execute(ds, "ALTER TABLE public.users ALTER COLUMN username DROP NOT NULL")
      intercept[MigrationException](executor.migrate(ds, initial))
      assertEquals(revisions(ds), "1")
    }
  }

  test("unmodeled constraints and defaults are rejected before DDL") {
    Vector(
      "ALTER TABLE public.users ADD PRIMARY KEY (username)" -> "primary key",
      "ALTER TABLE public.users ALTER COLUMN username SET DEFAULT 'anonymous'" -> "unsupported default",
      "CREATE INDEX users_login_idx ON public.users(username)" -> "unexpected index (\"username\")",
      "ALTER TABLE public.users ADD CHECK (username <> '')" -> "unexpected check constraint",
      "ALTER TABLE public.users ADD EXCLUDE (username WITH =)" -> "unsupported unmodeled constraints",
      "CREATE FUNCTION public.keep() RETURNS trigger LANGUAGE plpgsql AS $$BEGIN RETURN NEW; END$$; " +
        "CREATE TRIGGER users_keep BEFORE INSERT ON public.users FOR EACH ROW EXECUTE FUNCTION public.keep()" ->
        "unsupported triggers"
    ).foreach { (unsupported, message) =>
      withDatabase { ds =>
        fixture(ds)
        execute(ds, unsupported)
        val error = intercept[MigrationException](executor.migrate(ds, target))
        assert(error.getMessage.contains(message), error.getMessage)
        assertEquals(scalar(ds, "SELECT username FROM public.users"), "patrick")
        assertEquals(revisions(ds), "1")
      }
    }
  }

  test("primary keys are created, survive a key column rename and are verified") {
    withDatabase { ds =>
      val id = ColumnModel(SchemaId("ACCOUNT_ID"), SqlIdentifier("id"), SqlType.BigInt, false)
      val accounts = TableModel(
        SchemaId("ACCOUNT"),
        QualifiedName(SqlIdentifier("accounts"), Some(SqlIdentifier("public"))),
        Vector(id, login),
        Vector(id.id)
      )
      assertEquals(executor.migrate(ds, SchemaModel(Vector(accounts))).status, MigrationStatus.Applied)
      execute(ds, "INSERT INTO public.accounts VALUES (1, 'patrick')")
      val renamedKey = accounts.copy(columns = Vector(id.copy(name = SqlIdentifier("account_id")), login))
      assertEquals(executor.migrate(ds, SchemaModel(Vector(renamedKey))).status, MigrationStatus.Applied)
      assertEquals(scalar(ds, "SELECT username FROM public.accounts WHERE account_id = 1"), "patrick")
      intercept[SQLException](execute(ds, "INSERT INTO public.accounts VALUES (1, 'duplicate')"))
      execute(ds, "ALTER TABLE public.accounts DROP CONSTRAINT accounts_pkey")
      val error = intercept[MigrationException](executor.migrate(ds, SchemaModel(Vector(renamedKey))))
      assert(error.getMessage.contains("primary key"), error.getMessage)
    }
  }

  test("all supported native types can be verified and unchanged columns survive migration") {
    withDatabase { ds =>
      val extras = Vector(
        ColumnModel(SchemaId("N"), SqlIdentifier("n"), SqlType.Integer),
        ColumnModel(SchemaId("BIG"), SqlIdentifier("big"), SqlType.BigInt),
        ColumnModel(SchemaId("ACTIVE"), SqlIdentifier("active"), SqlType.Boolean),
        ColumnModel(SchemaId("DESCRIPTION"), SqlIdentifier("description"), SqlType.Text),
        ColumnModel(SchemaId("TOKEN"), SqlIdentifier("token"), SqlType.Uuid),
        ColumnModel(SchemaId("SEEN"), SqlIdentifier("seen_at"), SqlType.Timestamp(3)),
        ColumnModel(SchemaId("PAID"), SqlIdentifier("paid_at"), SqlType.TimestampWithTimeZone(6)),
        // Quotes and non-ASCII characters must survive the jsonb round trip of the stored model.
        ColumnModel(SchemaId("NOTE"), SqlIdentifier("Note \"ä\" 🙂"), SqlType.Varchar(20))
      )
      fixture(ds, SchemaModel(Vector(users.copy(columns = users.columns ++ extras))))
      val expanded = SchemaModel(Vector(renamed.copy(columns = renamed.columns ++ extras)))
      assertEquals(executor.migrate(ds, expanded).status, MigrationStatus.Applied)
      assertEquals(scalar(ds, "SELECT login_name FROM public.accounts"), "patrick")
      execute(
        ds,
        "UPDATE public.accounts SET token = '8f2c4c1e-3f6b-4a8e-9d3a-2b7c1e5f0a94', " +
          "seen_at = '2026-09-24 12:34:56.789', paid_at = '2026-09-24 12:34:56.123456+02'"
      )
      assertEquals(
        scalar(ds, "SELECT token::text || ' ' || seen_at::text FROM public.accounts"),
        "8f2c4c1e-3f6b-4a8e-9d3a-2b7c1e5f0a94 2026-09-24 12:34:56.789"
      )
      assertEquals(executor.migrate(ds, expanded).status, MigrationStatus.AlreadyApplied)
    }
  }

  test("a precision PostgreSQL cannot store is refused before a connection") {
    withDatabase { ds =>
      val precise = ColumnModel(SchemaId("SEEN"), SqlIdentifier("seen_at"), SqlType.Timestamp(9))
      val error = intercept[MigrationException](executor.migrate(
        ds,
        SchemaModel(Vector(users.copy(columns = users.columns :+ precise)))
      ))
      assertEquals(error.state, FailureState.NotStarted)
      assert(error.getMessage.contains("Table 'USER': table column has TIMESTAMP precision 9"), error.getMessage)
      noHistory(ds)
    }
  }

  test("further types round-trip data and are verified on restart") {
    withDatabase { ds =>
      val columns = Vector(
        ColumnModel(SchemaId("T_ID"), SqlIdentifier("id"), SqlType.SmallInt, nullable = false),
        ColumnModel(SchemaId("T_CODE"), SqlIdentifier("code"), SqlType.Char(3)),
        ColumnModel(SchemaId("T_PRICE"), SqlIdentifier("price"), SqlType.Numeric(10, 2)),
        ColumnModel(SchemaId("T_TOTAL"), SqlIdentifier("total"), SqlType.Numeric(38, 0)),
        ColumnModel(SchemaId("T_OPENS"), SqlIdentifier("opens_at"), SqlType.Time(0)),
        ColumnModel(SchemaId("T_WEIGHT"), SqlIdentifier("weight"), SqlType.Real),
        ColumnModel(SchemaId("T_RATIO"), SqlIdentifier("ratio"), SqlType.DoublePrecision),
        ColumnModel(SchemaId("T_DAY"), SqlIdentifier("day"), SqlType.Date),
        ColumnModel(SchemaId("T_DATA"), SqlIdentifier("data"), SqlType.Binary),
        ColumnModel(SchemaId("T_LOB"), SqlIdentifier("document"), SqlType.LargeObject),
        ColumnModel(SchemaId("T_JSON"), SqlIdentifier("settings"), SqlType.Json)
      )
      val typed = SchemaModel(Vector(TableModel(
        SchemaId("T"),
        QualifiedName(SqlIdentifier("typed"), Some(SqlIdentifier("public"))),
        columns,
        Vector(columns.head.id)
      )))
      assertEquals(executor.migrate(ds, typed).status, MigrationStatus.Applied)
      execute(
        ds,
        "INSERT INTO public.typed VALUES (1, 'EUR', 12.345, 99999999999999999999, '08:30:15', 1.5, 0.25, " +
          "'2026-09-24', '\\xcafe', lo_from_bytea(0, 'large'), '{\"theme\": \"dark\"}')"
      )
      assertEquals(scalar(ds, "SELECT settings ->> 'theme' FROM public.typed"), "dark")
      assertEquals(scalar(ds, "SELECT convert_from(lo_get(document), 'UTF8') FROM public.typed"), "large")
      assertEquals(
        scalar(ds, "SELECT concat_ws(' ', code, price, total, opens_at, weight, ratio, day, data) FROM public.typed"),
        "EUR 12.35 99999999999999999999 08:30:15 1.5 0.25 2026-09-24 \\xcafe"
      )
      assertEquals(executor.migrate(ds, typed).status, MigrationStatus.AlreadyApplied)
      execute(ds, "ALTER TABLE public.typed ALTER COLUMN price TYPE numeric(12,2), ALTER COLUMN settings TYPE json")
      val error = intercept[MigrationException](executor.migrate(ds, typed))
      assert(error.getMessage.contains("expected Numeric(10,2)"), error.getMessage)
      assert(
        error.getMessage.contains("column \"public\".\"typed\".\"settings\" type is pg_catalog.json"),
        error.getMessage
      )
    }
  }

  test("a different timestamp precision or a timestamp without precision is drift") {
    Vector("timestamp(6)", "timestamp", "timestamp(3) with time zone").foreach { actual =>
      withDatabase { ds =>
        val seen = ColumnModel(SchemaId("SEEN"), SqlIdentifier("seen_at"), SqlType.Timestamp(3))
        fixture(ds, SchemaModel(Vector(users.copy(columns = users.columns :+ seen))))
        execute(ds, s"ALTER TABLE public.users ALTER COLUMN seen_at TYPE $actual")
        val error = intercept[MigrationException](executor.migrate(
          ds,
          SchemaModel(Vector(users.copy(columns = users.columns :+ seen)))
        ))
        assert(error.getMessage.contains("expected Timestamp(3)"), error.getMessage)
      }
    }
  }

  private val customerId = ColumnModel(SchemaId("CUSTOMER_ID"), SqlIdentifier("id"), SqlType.BigInt, false)
  private val customers = TableModel(
    SchemaId("CUSTOMER"),
    QualifiedName(SqlIdentifier("customer"), Some(SqlIdentifier("crm"))),
    Vector(customerId),
    Vector(customerId.id)
  )
  private val invoiceId = ColumnModel(SchemaId("INVOICE_ID"), SqlIdentifier("id"), SqlType.BigInt, false)
  private val owner = ColumnModel(SchemaId("INVOICE_OWNER"), SqlIdentifier("customer_id"), SqlType.BigInt, false)
  private val correction = ColumnModel(SchemaId("INVOICE_CORRECTION"), SqlIdentifier("correction_id"), SqlType.BigInt)
  private val invoices = TableModel(
    SchemaId("INVOICE"),
    QualifiedName(SqlIdentifier("invoice"), Some(SqlIdentifier("public"))),
    Vector(invoiceId, owner, correction),
    Vector(invoiceId.id),
    Vector(
      ForeignKeyModel(Vector(owner.id), customers.id, customers.primaryKey),
      ForeignKeyModel(Vector(correction.id), SchemaId("INVOICE"), Vector(invoiceId.id))
    )
  )
  private val billing = SchemaModel(Vector(invoices, customers))

  private def billingFixture(ds: DataSource): Unit =
    execute(ds, "CREATE SCHEMA crm")
    assertEquals(executor.migrate(ds, billing), MigrationResult(1, MigrationStatus.Applied, 4))
    execute(ds, "INSERT INTO crm.customer VALUES (1)")
    execute(ds, "INSERT INTO public.invoice VALUES (10, 1, NULL), (11, 1, 10)")

  test("foreign keys across schemas and to the own table are created, enforced and verified on restart") {
    withDatabase { ds =>
      billingFixture(ds)
      intercept[SQLException](execute(ds, "INSERT INTO public.invoice VALUES (12, 2, NULL)"))
      intercept[SQLException](execute(ds, "INSERT INTO public.invoice VALUES (12, 1, 99)"))
      assertEquals(executor.migrate(ds, billing), MigrationResult(1, MigrationStatus.AlreadyApplied, 0))
    }
  }

  test("renaming referenced tables and key columns keeps foreign keys and data") {
    withDatabase { ds =>
      billingFixture(ds)
      val renamed = SchemaModel(Vector(
        invoices.copy(columns = Vector(invoiceId, owner.copy(name = SqlIdentifier("client_id")), correction)),
        customers.copy(
          name = customers.name.copy(name = SqlIdentifier("client")),
          columns = Vector(customerId.copy(name = SqlIdentifier("client_no")))
        )
      ))
      assertEquals(executor.migrate(ds, renamed), MigrationResult(2, MigrationStatus.Applied, 3))
      assertEquals(
        scalar(ds, "SELECT count(*) FROM public.invoice i JOIN crm.client c ON c.client_no = i.client_id"),
        "2"
      )
      intercept[SQLException](execute(ds, "INSERT INTO public.invoice VALUES (12, 2, NULL)"))
    }
  }

  test("a new association adds a nullable column and its foreign key to a populated table") {
    withDatabase { ds =>
      billingFixture(ds)
      val approver = ColumnModel(SchemaId("INVOICE_APPROVER"), SqlIdentifier("approver_id"), SqlType.BigInt)
      val approved = SchemaModel(Vector(
        invoices.copy(
          columns = invoices.columns :+ approver,
          foreignKeys = invoices.foreignKeys :+ ForeignKeyModel(Vector(approver.id), customers.id, customers.primaryKey)
        ),
        customers
      ))
      assertEquals(executor.migrate(ds, approved), MigrationResult(2, MigrationStatus.Applied, 2))
      execute(ds, "UPDATE public.invoice SET approver_id = 1")
      intercept[SQLException](execute(ds, "UPDATE public.invoice SET approver_id = 2"))
    }
  }

  test("tenant-scoped unique target and ON DELETE CASCADE migrate and validate on restart") {
    withDatabase { ds =>
      val parentId = ColumnModel(SchemaId("parent/id"), SqlIdentifier("id"), SqlType.Uuid, nullable = false)
      val parentTenant = ColumnModel(SchemaId("parent/tenant"), SqlIdentifier("tenant"), SqlType.Text, nullable = false)
      val parent = TableModel(
        SchemaId("parent"),
        QualifiedName(SqlIdentifier("parent"), Some(SqlIdentifier("public"))),
        Vector(parentId, parentTenant),
        Vector(parentId.id),
        uniqueKeys = Vector(UniqueKeyModel(Vector(parentId.id, parentTenant.id)))
      )
      val ref = ColumnModel(SchemaId("translation/ref"), SqlIdentifier("page_id"), SqlType.Uuid, nullable = false)
      val locale = ColumnModel(SchemaId("translation/locale"), SqlIdentifier("locale"), SqlType.Text, nullable = false)
      val scope = ColumnModel(SchemaId("translation/tenant"), SqlIdentifier("tenant"), SqlType.Text, nullable = false)
      val translation = TableModel(
        SchemaId("translation"),
        QualifiedName(SqlIdentifier("translation"), Some(SqlIdentifier("public"))),
        Vector(ref, locale, scope),
        Vector(ref.id, locale.id),
        foreignKeys = Vector(ForeignKeyModel(
          Vector(ref.id, scope.id),
          parent.id,
          Vector(parentId.id, parentTenant.id),
          onDeleteCascade = true
        ))
      )
      val model = SchemaModel(Vector(parent, translation))
      assertEquals(executor.migrate(ds, model).status, MigrationStatus.Applied)
      assertEquals(executor.migrate(ds, model).status, MigrationStatus.AlreadyApplied)
      val id = "'00000000-0000-0000-0000-000000000001'"
      execute(ds, s"INSERT INTO public.parent VALUES ($id, 'tenant-a')")
      intercept[SQLException](execute(
        ds,
        s"INSERT INTO public.translation VALUES ($id, 'de', 'tenant-b')"
      ))
      execute(ds, s"INSERT INTO public.translation VALUES ($id, 'de', 'tenant-a')")
      execute(ds, s"DELETE FROM public.parent WHERE id = $id")
      assertEquals(scalar(ds, "SELECT count(*) FROM public.translation"), "0")
      assertEquals(executor.migrate(ds, model).status, MigrationStatus.AlreadyApplied)
    }
  }

  test("missing, extra and cascading foreign keys and references from unmodeled tables block the start") {
    Vector(
      "ALTER TABLE public.invoice DROP CONSTRAINT invoice_customer_id_fkey" -> "is missing from",
      "ALTER TABLE public.invoice ADD FOREIGN KEY (customer_id) REFERENCES crm.customer (id)" ->
        "unexpected foreign key",
      "ALTER TABLE public.invoice DROP CONSTRAINT invoice_customer_id_fkey, " +
        "ADD FOREIGN KEY (customer_id) REFERENCES crm.customer (id) ON DELETE CASCADE" -> "unexpected foreign key",
      "CREATE TABLE public.audit (customer_id bigint REFERENCES crm.customer (id))" ->
        "unmodeled table \"public\".\"audit\""
    ).foreach { (change, message) =>
      withDatabase { ds =>
        billingFixture(ds)
        execute(ds, change)
        val error = intercept[MigrationException](executor.migrate(ds, billing))
        assert(error.getMessage.contains(message), error.getMessage)
      }
    }
  }

  private val tenant = ColumnModel(SchemaId("USER_TENANT"), SqlIdentifier("tenant"), SqlType.Text)
  private val uniqueUsers = SchemaModel(Vector(users.copy(
    columns = users.columns :+ tenant,
    uniqueKeys = Vector(UniqueKeyModel(Vector(login.id)), UniqueKeyModel(Vector(tenant.id, login.id)))
  )))

  test("unique keys are created with the table, enforced and verified on restart") {
    withDatabase { ds =>
      fixture(ds, uniqueUsers)
      intercept[SQLException](execute(ds, "INSERT INTO public.users(username) VALUES ('patrick')"))
      assertEquals(executor.migrate(ds, uniqueUsers), MigrationResult(1, MigrationStatus.AlreadyApplied, 0))
    }
  }

  test("a unique key added to a populated table keeps its rows; duplicate rows roll the migration back") {
    val keyed = SchemaModel(Vector(users.copy(uniqueKeys = Vector(UniqueKeyModel(Vector(login.id))))))
    withDatabase { ds =>
      fixture(ds)
      assertEquals(executor.migrate(ds, keyed), MigrationResult(2, MigrationStatus.Applied, 1))
      intercept[SQLException](execute(ds, "INSERT INTO public.users VALUES ('patrick')"))
    }
    withDatabase { ds =>
      fixture(ds)
      execute(ds, "INSERT INTO public.users VALUES ('patrick')")
      assertEquals(intercept[MigrationException](executor.migrate(ds, keyed)).state, FailureState.RolledBack)
      assertEquals(revisions(ds), "1")
      assertEquals(scalar(ds, "SELECT count(*) FROM public.users"), "2")
    }
  }

  test("renaming a table and its unique columns keeps the unique keys") {
    withDatabase { ds =>
      fixture(ds, uniqueUsers)
      val renamedUnique = SchemaModel(Vector(uniqueUsers.tables.head.copy(
        name = renamed.name,
        columns = Vector(login.copy(name = SqlIdentifier("login_name")), tenant.copy(name = SqlIdentifier("tenant_id")))
      )))
      assertEquals(executor.migrate(ds, renamedUnique), MigrationResult(2, MigrationStatus.Applied, 3))
      intercept[SQLException](execute(ds, "INSERT INTO public.accounts(login_name) VALUES ('patrick')"))
      assertEquals(executor.migrate(ds, renamedUnique).status, MigrationStatus.AlreadyApplied)
    }
  }

  test("missing, extra, reordered, deferrable, covering and index-only unique keys block the start") {
    Vector(
      "ALTER TABLE public.users DROP CONSTRAINT users_username_key" -> "unique key (\"username\") is missing",
      "ALTER TABLE public.users ADD UNIQUE (tenant)" -> "unexpected unique key (\"tenant\")",
      "ALTER TABLE public.users DROP CONSTRAINT users_tenant_username_key, ADD UNIQUE (username, tenant)" ->
        "unexpected unique key (\"username\", \"tenant\")",
      "ALTER TABLE public.users DROP CONSTRAINT users_username_key, ADD UNIQUE (username) DEFERRABLE" ->
        "unsupported deferrable checking",
      "ALTER TABLE public.users DROP CONSTRAINT users_username_key, ADD UNIQUE (username) INCLUDE (tenant)" ->
        "unsupported INCLUDE columns",
      "ALTER TABLE public.users DROP CONSTRAINT users_username_key; " +
        "CREATE UNIQUE INDEX users_login ON public.users (username)" ->
        "unsupported uniqueness without a unique constraint"
    ).foreach { (change, message) =>
      withDatabase { ds =>
        fixture(ds, uniqueUsers)
        execute(ds, change)
        val error = intercept[MigrationException](executor.migrate(ds, uniqueUsers))
        assert(error.getMessage.contains(message), error.getMessage)
      }
    }
  }

  test("a NULLS NOT DISTINCT unique key blocks the start on PostgreSQL 15 and newer") {
    withDatabase { ds =>
      assume(scalar(ds, "SHOW server_version_num").toInt >= 150000, "NULLS NOT DISTINCT needs PostgreSQL 15")
      fixture(ds, uniqueUsers)
      execute(
        ds,
        "ALTER TABLE public.users DROP CONSTRAINT users_username_key, ADD UNIQUE NULLS NOT DISTINCT (username)"
      )
      val error = intercept[MigrationException](executor.migrate(ds, uniqueUsers))
      assert(error.getMessage.contains("unsupported NULLS NOT DISTINCT"), error.getMessage)
    }
  }

  private val indexedUsers = SchemaModel(Vector(users.copy(
    columns = users.columns :+ tenant,
    indexes = Vector(
      IndexModel(Vector(IndexColumn(login.id))),
      IndexModel(Vector(IndexColumn(tenant.id), IndexColumn(login.id, descending = true)))
    )
  )))

  test("indexes are created after their table and verified on restart") {
    withDatabase { ds =>
      assertEquals(executor.migrate(ds, indexedUsers), MigrationResult(1, MigrationStatus.Applied, 3))
      assertEquals(
        scalar(ds, "SELECT count(*) FROM pg_indexes WHERE schemaname = 'public' AND tablename = 'users'"),
        "2"
      )
      assertEquals(executor.migrate(ds, indexedUsers), MigrationResult(1, MigrationStatus.AlreadyApplied, 0))
    }
  }

  test("an index added to a populated table keeps its rows, and renames keep indexes") {
    withDatabase { ds =>
      fixture(ds)
      assertEquals(executor.migrate(ds, indexedUsers), MigrationResult(2, MigrationStatus.Applied, 3))
      val renamedIndexed = SchemaModel(Vector(indexedUsers.tables.head.copy(
        name = renamed.name,
        columns = Vector(login.copy(name = SqlIdentifier("login_name")), tenant.copy(name = SqlIdentifier("tenant_id")))
      )))
      assertEquals(executor.migrate(ds, renamedIndexed), MigrationResult(3, MigrationStatus.Applied, 3))
      assertEquals(scalar(ds, "SELECT login_name FROM public.accounts"), "patrick")
      assertEquals(executor.migrate(ds, renamedIndexed).status, MigrationStatus.AlreadyApplied)
    }
  }

  test("missing, extra, reordered and non-plain indexes block the start") {
    Vector(
      "DROP INDEX public.users_username_idx" -> "index (\"username\") is missing",
      "CREATE INDEX ON public.users (tenant)" -> "unexpected index (\"tenant\")",
      "DROP INDEX public.users_username_idx; CREATE INDEX ON public.users (username DESC)" ->
        "unexpected index (\"username\" DESC)",
      "DROP INDEX public.users_username_idx; CREATE INDEX ON public.users (username) WHERE tenant IS NULL" ->
        "unsupported partial predicate",
      "DROP INDEX public.users_username_idx; CREATE INDEX ON public.users (lower(username))" ->
        "unsupported expressions",
      "DROP INDEX public.users_username_idx; CREATE INDEX ON public.users USING hash (username)" ->
        "unsupported access method hash",
      "DROP INDEX public.users_username_idx; CREATE INDEX ON public.users (username) INCLUDE (tenant)" ->
        "unsupported INCLUDE columns",
      "DROP INDEX public.users_username_idx; CREATE INDEX ON public.users (username varchar_pattern_ops)" ->
        "unsupported operator class",
      "DROP INDEX public.users_username_idx; CREATE INDEX ON public.users (username COLLATE \"C\")" ->
        "unsupported collation",
      "DROP INDEX public.users_username_idx; CREATE INDEX ON public.users (username NULLS FIRST)" ->
        "unsupported NULLS ordering"
    ).foreach { (change, message) =>
      withDatabase { ds =>
        executor.migrate(ds, indexedUsers)
        execute(ds, change)
        val error = intercept[MigrationException](executor.migrate(ds, indexedUsers))
        assert(error.getMessage.contains(message), s"$change: ${error.getMessage}")
      }
    }
  }

  private val status = ColumnModel(
    SchemaId("USER_STATUS"),
    SqlIdentifier("status"),
    SqlType.Varchar(10),
    check = Some(ColumnCheck.AllowedValues(Vector("NEW", "ACTIVE")))
  )
  private val level = ColumnModel(
    SchemaId("USER_LEVEL"),
    SqlIdentifier("level"),
    SqlType.SmallInt,
    check = Some(ColumnCheck.Range(0, 2))
  )
  private val checkedUsers = SchemaModel(Vector(users.copy(columns = users.columns ++ Vector(status, level))))
  private def withChecks(statusCheck: Option[ColumnCheck], levelCheck: Option[ColumnCheck] = level.check) =
    SchemaModel(Vector(users.copy(columns =
      users.columns ++ Vector(status.copy(check = statusCheck), level.copy(check = levelCheck))
    )))

  test("column checks are created, enforced and verified on restart") {
    withDatabase { ds =>
      fixture(ds, checkedUsers)
      execute(ds, "UPDATE public.users SET status = 'ACTIVE', level = 2")
      intercept[SQLException](execute(ds, "UPDATE public.users SET status = 'GONE'"))
      intercept[SQLException](execute(ds, "UPDATE public.users SET level = 3"))
      assertEquals(executor.migrate(ds, checkedUsers), MigrationResult(1, MigrationStatus.AlreadyApplied, 0))
    }
  }

  test("an extended enum widens the check; a narrowed one is refused by existing rows; renames keep checks") {
    withDatabase { ds =>
      fixture(ds, checkedUsers)
      execute(ds, "UPDATE public.users SET status = 'ACTIVE'")
      val extended = withChecks(Some(ColumnCheck.AllowedValues(Vector("NEW", "ACTIVE", "BLOCKED"))))
      assertEquals(executor.migrate(ds, extended), MigrationResult(2, MigrationStatus.Applied, 1))
      execute(ds, "UPDATE public.users SET status = 'BLOCKED'")
      val narrowed = withChecks(Some(ColumnCheck.AllowedValues(Vector("NEW", "ACTIVE"))), Some(ColumnCheck.Range(0, 1)))
      assertEquals(intercept[MigrationException](executor.migrate(ds, narrowed)).state, FailureState.RolledBack)
      assertEquals(revisions(ds), "2")
      val renamedChecked = SchemaModel(Vector(extended.tables.head.copy(columns =
        extended.tables.head.columns.map(c =>
          if c.id == status.id then c.copy(name = SqlIdentifier("state")) else c
        )
      )))
      assertEquals(executor.migrate(ds, renamedChecked), MigrationResult(3, MigrationStatus.Applied, 1))
      intercept[SQLException](execute(ds, "UPDATE public.users SET state = 'GONE'"))
      val unchecked = SchemaModel(Vector(renamedChecked.tables.head.copy(columns =
        renamedChecked.tables.head.columns.map(_.copy(check = None))
      )))
      assertEquals(executor.migrate(ds, unchecked), MigrationResult(4, MigrationStatus.Applied, 2))
      execute(ds, "UPDATE public.users SET state = 'GONE', level = 7")
    }
  }

  test("deparsed and restored column and named table checks preserve history and validation") {
    withDatabase { ds =>
      val model = checkedUsers.copy(tables =
        checkedUsers.tables.map(_.copy(checks =
          Vector(
            TableCheck(SqlIdentifier("status_table_check"), "status IN ('NEW', 'ACTIVE')")
          )
        ))
      )
      fixture(ds, model)
      val definitions = Using.resource(ds.getConnection) { connection =>
        Using.resource(connection.createStatement()) { statement =>
          Using.resource(statement.executeQuery(
            "SELECT conname, pg_get_constraintdef(oid) FROM pg_constraint WHERE conrelid='public.users'::regclass AND contype='c'"
          )) { rows =>
            val found = Vector.newBuilder[(String, String)]
            while rows.next() do found += rows.getString(1) -> rows.getString(2)
            found.result()
          }
        }
      }
      def quoted(name: String) = "\"" + name.replace("\"", "\"\"") + "\""
      definitions.foreach { (name, definition) =>
        execute(
          ds,
          s"ALTER TABLE public.users DROP CONSTRAINT ${quoted(name)}, ADD CONSTRAINT ${quoted(name)} $definition"
        )
      }
      assertEquals(executor.migrate(ds, model).status, MigrationStatus.AlreadyApplied)
      assertEquals(revisions(ds), "1")
      intercept[SQLException](execute(ds, "UPDATE public.users SET status='GONE'"))
      val extended = model.copy(tables =
        model.tables.map(table =>
          table.copy(columns =
            table.columns :+
              ColumnModel(SchemaId("AFTER_RESTORE"), SqlIdentifier("after_restore"), SqlType.Text)
          )
        )
      )
      assertEquals(executor.migrate(ds, extended).status, MigrationStatus.Applied)
      assertEquals(executor.migrate(ds, extended).status, MigrationStatus.AlreadyApplied)
      assertEquals(revisions(ds), "2")
    }
  }

  test("missing, foreign, NOT VALID and changed check constraints block the start, also under their own name") {
    val statusName = PostgreSqlDialect.checkName(status.id, status.check.get).value
    val levelName = PostgreSqlDialect.checkName(level.id, level.check.get).value
    Vector(
      s"ALTER TABLE public.users DROP CONSTRAINT $statusName" -> "is missing from",
      s"ALTER TABLE public.users DROP CONSTRAINT $statusName, ADD CONSTRAINT $statusName CHECK (level > 0)" ->
        "covers (\"level\"); expected (\"status\")",
      s"ALTER TABLE public.users DROP CONSTRAINT $statusName, " +
        s"ADD CONSTRAINT $statusName CHECK (status IN ('NEW', 'ACTIVE')) NOT VALID" -> "unsupported NOT VALID state",
      s"ALTER TABLE public.users DROP CONSTRAINT $statusName, " +
        s"ADD CONSTRAINT $statusName CHECK (status IN ('NEW', 'ACTIVE', 'GONE'))" ->
        s"check constraint \"$statusName\" of \"public\".\"users\" is CHECK (((status)::text = ANY",
      s"ALTER TABLE public.users DROP CONSTRAINT $levelName, ADD CONSTRAINT $levelName CHECK (level > -100)" ->
        (s"check constraint \"$levelName\" of \"public\".\"users\" is CHECK ((level > '-100'::integer)); " +
          "expected CHECK (((level >= 0) AND (level <= 2))).")
    ).foreach { (change, message) =>
      withDatabase { ds =>
        fixture(ds, checkedUsers)
        execute(ds, change)
        val error = intercept[MigrationException](executor.migrate(ds, checkedUsers))
        assert(error.getMessage.contains(message), s"$change: ${error.getMessage}")
      }
    }
  }

  test(
    "Hibernate entities with associations, collections, inheritance, enums, keys, indexes and generated keys migrate end to end"
  ) {
    import com.anjunar.hibernateddl.hibernate.*
    val model = TestMetadata.read(
      classOf[Article],
      classOf[Label],
      classOf[Invoice],
      classOf[LegacyCustomer],
      classOf[Account],
      classOf[Shipment],
      classOf[Measurement],
      classOf[Letter],
      classOf[Purchase],
      classOf[Generated],
      classOf[Ticket],
      classOf[Voucher],
      classOf[Animal],
      classOf[Cat],
      classOf[Dog],
      classOf[Vehicle],
      classOf[Car],
      classOf[Payment],
      classOf[CardPayment],
      classOf[TransferPayment],
      classOf[Shelf],
      classOf[Profile],
      classOf[Document],
      classOf[Settings]
    )
      .fold(errors => fail(errors.mkString("\n")), identity)
    withDatabase { ds =>
      val result = executor.migrate(ds, model)
      assertEquals(result.status, MigrationStatus.Applied)
      assert(result.statementCount > model.tables.size, result)
      execute(
        ds,
        "INSERT INTO public.article VALUES (1); INSERT INTO public.label VALUES (7); " +
          "INSERT INTO public.article_keyword VALUES (1, 'scala'); INSERT INTO public.article_label VALUES (1, 7); " +
          "INSERT INTO public.article_statuses VALUES (1, 'Sent')"
      )
      intercept[SQLException](execute(ds, "INSERT INTO public.article_label VALUES (1, 8)"))
      intercept[SQLException](execute(ds, "INSERT INTO public.article_statuses VALUES (1, 'Lost')"))
      assertEquals(
        scalar(ds, "SELECT nextval('public.voucher_numbers') || ',' || nextval('public.generated_seq')"),
        "100,1"
      )
      execute(ds, "INSERT INTO public.ticket DEFAULT VALUES")
      assertEquals(scalar(ds, "SELECT id FROM public.ticket"), "1")
      execute(
        ds,
        "INSERT INTO public.animal (dtype, id, name, lives) VALUES ('Cat', 1, 'Tom', 9); " +
          "INSERT INTO public.vehicle (id, wheels) VALUES (1, 4); INSERT INTO public.car (id, seats) VALUES (1, 5); " +
          "INSERT INTO public.cardpayment (id, amount, card) VALUES (nextval('public.payment_seq'), 10, 'visa')"
      )
      intercept[SQLException](execute(ds, "INSERT INTO public.animal (dtype, id) VALUES ('Horse', 2)"))
      intercept[SQLException](execute(ds, "INSERT INTO public.car (id, seats) VALUES (2, 5)"))
      execute(
        ds,
        "INSERT INTO public.shelf (id) VALUES (1); " +
          "INSERT INTO public.shelf_titles (shelf_id, lang, titles) VALUES (1, 'de', 'Regal'), (1, 'en', 'Shelf'); " +
          "INSERT INTO public.shelf_weights (shelf_id, label_id, weights) VALUES (1, 7, 3)"
      )
      intercept[SQLException](execute(
        ds,
        "INSERT INTO public.shelf_titles (shelf_id, lang, titles) VALUES (1, 'de', 'Brett')"
      ))
      intercept[SQLException](execute(
        ds,
        "INSERT INTO public.shelf_weights (shelf_id, label_id, weights) VALUES (1, 8, 1)"
      ))
      execute(
        ds,
        "INSERT INTO public.profile (id, name) VALUES (1, 'Ada'); " +
          "INSERT INTO public.profile_details (id, bio) VALUES (1, 'Mathematician')"
      )
      intercept[SQLException](execute(ds, "INSERT INTO public.profile_details (id, bio) VALUES (2, 'Nobody')"))
      assertEquals(executor.migrate(ds, model), MigrationResult(1, MigrationStatus.AlreadyApplied, 0))
    }
  }

  private val keySequence = SequenceModel(
    SchemaId("USER_SEQUENCE"),
    QualifiedName(SqlIdentifier("users_SEQ"), Some(SqlIdentifier("public"))),
    1,
    50
  )
  private val sequenced = SchemaModel(Vector(users), Vector(keySequence))

  test("sequences are created, renamed with their current value and verified on restart") {
    withDatabase { ds =>
      assertEquals(executor.migrate(ds, sequenced), MigrationResult(1, MigrationStatus.Applied, 2))
      assertEquals(
        scalar(ds, "SELECT nextval('public.\"users_SEQ\"') || ',' || nextval('public.\"users_SEQ\"')"),
        "1,51"
      )
      val renamedSequence = SchemaModel(
        Vector(users),
        Vector(keySequence.copy(name = keySequence.name.copy(name = SqlIdentifier("accounts_SEQ"))))
      )
      assertEquals(executor.migrate(ds, renamedSequence), MigrationResult(2, MigrationStatus.Applied, 1))
      assertEquals(scalar(ds, "SELECT nextval('public.\"accounts_SEQ\"')"), "101")
      assertEquals(executor.migrate(ds, renamedSequence).status, MigrationStatus.AlreadyApplied)
    }
  }

  test("a missing, changed, cycling or column-owned sequence blocks the start") {
    Vector(
      "DROP SEQUENCE public.\"users_SEQ\"" -> "sequence \"public\".\"users_SEQ\" does not exist",
      "ALTER SEQUENCE public.\"users_SEQ\" INCREMENT BY 1" -> "has increment 1; expected 50",
      "ALTER SEQUENCE public.\"users_SEQ\" CYCLE" -> "has cycling true; expected false",
      "ALTER SEQUENCE public.\"users_SEQ\" AS integer" -> "has type integer; expected bigint",
      "ALTER SEQUENCE public.\"users_SEQ\" OWNED BY public.users.username" -> "unsupported ownership by a column",
      "DROP SEQUENCE public.\"users_SEQ\"; CREATE TABLE public.\"users_SEQ\" (x int)" -> "is not a sequence"
    ).foreach { (change, message) =>
      withDatabase { ds =>
        executor.migrate(ds, sequenced)
        execute(ds, change)
        val error = intercept[MigrationException](executor.migrate(ds, sequenced))
        assert(error.getMessage.contains(message), s"$change: ${error.getMessage}")
      }
    }
  }

  test("identity columns generate keys, keep explicit values and are verified") {
    val key = ColumnModel(SchemaId("TICKET_ID"), SqlIdentifier("id"), SqlType.BigInt, nullable = false, identity = true)
    val subject = ColumnModel(SchemaId("TICKET_SUBJECT"), SqlIdentifier("subject"), SqlType.Text)
    val tickets = SchemaModel(Vector(TableModel(
      SchemaId("TICKET"),
      QualifiedName(SqlIdentifier("ticket"), Some(SqlIdentifier("public"))),
      Vector(key, subject),
      Vector(key.id)
    )))
    withDatabase { ds =>
      assertEquals(executor.migrate(ds, tickets).status, MigrationStatus.Applied)
      execute(
        ds,
        "INSERT INTO public.ticket (subject) VALUES ('first'); INSERT INTO public.ticket VALUES (100, 'explicit')"
      )
      assertEquals(scalar(ds, "SELECT string_agg(id::text, ',' ORDER BY id) FROM public.ticket"), "1,100")
      assertEquals(executor.migrate(ds, tickets).status, MigrationStatus.AlreadyApplied)
      execute(ds, "ALTER TABLE public.ticket ALTER COLUMN id SET MAXVALUE 2 SET CYCLE")
      val cycling = intercept[MigrationException](executor.migrate(ds, tickets)).getMessage
      assert(
        cycling.contains("identity column \"public\".\"ticket\".\"id\" generates with maximum 2; " +
          s"expected ${Long.MaxValue}"),
        cycling
      )
      assert(cycling.contains("generates with cycling true; expected false"), cycling)
      execute(
        ds,
        "ALTER TABLE public.ticket ALTER COLUMN id SET MAXVALUE 9223372036854775807 SET NO CYCLE SET INCREMENT BY 5"
      )
      assert(intercept[MigrationException](executor.migrate(ds, tickets)).getMessage
        .contains("generates with increment 5; expected 1"))
      execute(ds, "ALTER TABLE public.ticket ALTER COLUMN id SET INCREMENT BY 1")
      assertEquals(executor.migrate(ds, tickets).status, MigrationStatus.AlreadyApplied)
      execute(ds, "ALTER TABLE public.ticket ALTER COLUMN id SET GENERATED ALWAYS")
      assert(intercept[MigrationException](executor.migrate(
        ds,
        tickets
      )).getMessage.contains("GENERATED ALWAYS identity"))
      execute(ds, "ALTER TABLE public.ticket ALTER COLUMN id DROP IDENTITY")
      assert(intercept[MigrationException](executor.migrate(
        ds,
        tickets
      )).getMessage.contains("identity=false; expected true"))
    }
    // Smaller key types get identity sequences of their own type and maximum.
    val small = SchemaModel(Vector(TableModel(
      SchemaId("SMALL"),
      QualifiedName(SqlIdentifier("small"), Some(SqlIdentifier("public"))),
      Vector(
        key.copy(id = SchemaId("SMALL_ID"), dataType = SqlType.SmallInt),
        key.copy(id = SchemaId("SMALL_NUMBER"), name = SqlIdentifier("number"), dataType = SqlType.Integer)
      ),
      Vector(SchemaId("SMALL_ID"))
    )))
    withDatabase { ds =>
      assertEquals(executor.migrate(ds, small).status, MigrationStatus.Applied)
      assertEquals(executor.migrate(ds, small).status, MigrationStatus.AlreadyApplied)
    }
  }

  test("a tampered stored model blocks the start") {
    withDatabase { ds =>
      fixture(ds)
      execute(ds, "UPDATE __hibernate_ddl.schema_history SET model = jsonb_set(model, '{tables,0,name}', '\"people\"')")
      val error = intercept[MigrationException](executor.migrate(ds, initial))
      assert(error.getMessage.contains("does not match its fingerprint"), error.getMessage)
      assertEquals(revisions(ds), "1")
    }
  }

  test("a history table created by another version is refused, not altered") {
    withDatabase { ds =>
      execute(ds, "CREATE SCHEMA __hibernate_ddl")
      execute(
        ds,
        "CREATE TABLE __hibernate_ddl.schema_history (migration_id varchar(200) PRIMARY KEY, to_revision bigint)"
      )
      val error = intercept[MigrationException](executor.migrate(ds, initial))
      assert(error.getMessage.contains("another version"), error.getMessage)
      assertEquals(scalar(ds, "SELECT to_regclass('public.users') IS NULL"), "t")
    }
  }

  private val adopting =
    new JdbcMigrationExecutor(PostgreSqlMigrationBackend, ExecutionOptions(adoptExistingSchema = true))

  test("a database created by Hibernate's hbm2ddl is adopted as revision 1 only when enabled, then migrates normally") {
    import com.anjunar.hibernateddl.hibernate.*
    val classes = Seq(
      classOf[Purchase],
      classOf[Invoice],
      classOf[LegacyCustomer],
      classOf[Account],
      classOf[Shipment],
      classOf[Generated],
      classOf[Ticket],
      classOf[Voucher],
      classOf[Vehicle],
      classOf[Car],
      classOf[Payment],
      classOf[CardPayment],
      classOf[TransferPayment],
      classOf[Profile],
      classOf[Document],
      classOf[Settings]
    )
    val model = TestMetadata.read(classes*).fold(errors => fail(errors.mkString("\n")), identity)
    withDatabase { ds =>
      execute(ds, TestMetadata.createScript(classes*))
      val refused = intercept[MigrationException](executor.migrate(ds, model))
      assertEquals(refused.state, FailureState.RolledBack)
      assert(
        refused.getMessage.contains("no schema history but already contains public.account, public.car"),
        refused.getMessage
      )
      noHistory(ds)
      assertEquals(adopting.migrate(ds, model), MigrationResult(1, MigrationStatus.Adopted, 0))
      assertEquals(scalar(ds, "SELECT cardinality(statements) FROM __hibernate_ddl.schema_history"), "0")
      assertEquals(adopting.migrate(ds, model), MigrationResult(1, MigrationStatus.AlreadyApplied, 0))
      val note = ColumnModel(SchemaId("9d8e7f60/5f607182"), SqlIdentifier("note"), SqlType.Text)
      val extended = model.copy(tables =
        model.tables.map(t => if t.id.value == "9d8e7f60" then t.copy(columns = t.columns :+ note) else t)
      )
      assertEquals(executor.migrate(ds, extended), MigrationResult(2, MigrationStatus.Applied, 1))
    }
  }

  test("adoption refuses a database that lacks a table or differs from the target, and records nothing") {
    withDatabase { ds =>
      execute(ds, "CREATE TABLE public.users (username varchar(100) NOT NULL, extra text)")
      val drift = intercept[MigrationException](adopting.migrate(ds, initial))
      assert(drift.getMessage.contains("Adopted schema does not match database"), drift.getMessage)
      assert(drift.getMessage.contains("unexpected column \"extra\""), drift.getMessage)
      val other = TableModel(
        SchemaId("OTHER"),
        QualifiedName(SqlIdentifier("others"), Some(SqlIdentifier("public"))),
        Vector(ColumnModel(SchemaId("OTHER_NOTE"), SqlIdentifier("note"), SqlType.Text))
      )
      val missing = intercept[MigrationException](adopting.migrate(ds, SchemaModel(Vector(users, other))))
      assert(missing.getMessage.contains("missing: public.others"), missing.getMessage)
      noHistory(ds)
      assertEquals(scalar(ds, "SELECT count(*) FROM public.users"), "0")
    }
  }

  test("Hibernate's checks carry PostgreSQL's names and block adoption until renamed; their definitions then match") {
    import com.anjunar.hibernateddl.hibernate.*
    // Enums by name and ordinal, a discriminator and enums in a collection table.
    val classes = Seq(classOf[Letter], classOf[Animal], classOf[Cat], classOf[Dog], classOf[Article], classOf[Label])
    val model = TestMetadata.read(classes*).fold(errors => fail(errors.mkString("\n")), identity)
    withDatabase { ds =>
      execute(ds, TestMetadata.createScript(classes*))
      val drift = intercept[MigrationException](adopting.migrate(ds, model))
      assert(drift.getMessage.contains("unexpected check constraint \"letter_status_check\""), drift.getMessage)
      assert(drift.getMessage.contains("on column \"status\" is missing"), drift.getMessage)
      noHistory(ds)
      val checks =
        for table <- model.tables; column <- table.columns; check <- column.check yield (table, column, check)
      assertEquals(
        checks.map((t, c, _) => s"${t.name.name.value}.${c.name.value}").sorted,
        Vector("animal.dtype", "article_statuses.statuses", "letter.Stage", "letter.priority", "letter.status")
      )
      val renames = PostgreSqlMigrationBackend.planHibernateCheckRenames(ds, model)
        .fold(errors => fail(errors.mkString("; ")), identity)
      assertEquals(renames.size, checks.size)
      noHistory(ds)
      renames.foreach(execute(ds, _))
      assertEquals(adopting.migrate(ds, model), MigrationResult(1, MigrationStatus.Adopted, 0))
    }
  }

  test("the check rename plan refuses a changed Hibernate constraint") {
    import com.anjunar.hibernateddl.hibernate.*
    val model = TestMetadata.read(classOf[Letter]).fold(errors => fail(errors.mkString("; ")), identity)
    withDatabase { ds =>
      execute(ds, TestMetadata.createScript(classOf[Letter]))
      execute(ds, "ALTER TABLE public.letter DROP CONSTRAINT letter_status_check")
      execute(ds, "ALTER TABLE public.letter ADD CONSTRAINT letter_status_check CHECK (status IN ('Draft'))")
      val plan = PostgreSqlMigrationBackend.planHibernateCheckRenames(ds, model)
      assert(plan.isLeft, plan)
      assert(plan.swap.toOption.get.exists(_.contains("No equivalent check")), plan)
      noHistory(ds)
    }
  }

  test("approved drops delete a column with its keys, referencing tables together and a sequence; views block them") {
    def column(id: String, name: String, dataType: SqlType = SqlType.BigInt, nullable: Boolean = true) =
      ColumnModel(SchemaId(id), SqlIdentifier(name), dataType, nullable)
    def table(id: String, name: String, columns: ColumnModel*) =
      TableModel(
        SchemaId(id),
        QualifiedName(SqlIdentifier(name), Some(SqlIdentifier("public"))),
        columns.toVector,
        Vector(columns.head.id)
      )
    val parent = table("P", "parent", column("P_ID", "id", nullable = false), column("P_BUDDY", "buddy_id"))
    val buddy = table("B", "buddy", column("B_ID", "id", nullable = false), column("B_PARENT", "parent_id"))
    val parentId = column("C_PARENT", "parent_id")
    val label = column("C_LABEL", "label", SqlType.Text)
    val child = table("C", "child", column("C_ID", "id", nullable = false), parentId, label).copy(
      foreignKeys = Vector(ForeignKeyModel(Vector(parentId.id), parent.id, parent.primaryKey)),
      uniqueKeys = Vector(UniqueKeyModel(Vector(label.id, parentId.id))),
      indexes = Vector(IndexModel(Vector(IndexColumn(parentId.id))))
    )
    val sequence =
      SequenceModel(SchemaId("C_SEQ"), QualifiedName(SqlIdentifier("child_seq"), Some(SqlIdentifier("public"))), 1, 50)
    val before = SchemaModel(
      Vector(
        parent.copy(foreignKeys = Vector(ForeignKeyModel(Vector(SchemaId("P_BUDDY")), buddy.id, buddy.primaryKey))),
        buddy.copy(foreignKeys = Vector(ForeignKeyModel(Vector(SchemaId("B_PARENT")), parent.id, parent.primaryKey))),
        child
      ),
      Vector(sequence)
    )
    val after = SchemaModel(Vector(child.copy(
      columns = child.columns.filterNot(_ == parentId),
      foreignKeys = Vector.empty,
      uniqueKeys = Vector.empty,
      indexes = Vector.empty
    )))
    val approvals = Set[Approval](
      Approval.Drop(parentId.id),
      Approval.Drop(parent.id),
      Approval.Drop(buddy.id),
      Approval.Drop(sequence.id)
    )
    val approved = new JdbcMigrationExecutor(PostgreSqlMigrationBackend, ExecutionOptions(approvals = approvals))
    withDatabase { ds =>
      assertEquals(executor.migrate(ds, before).status, MigrationStatus.Applied)
      execute(ds, "INSERT INTO public.parent VALUES (1, NULL); INSERT INTO public.child VALUES (1, 1, 'kept')")
      val unapproved = intercept[MigrationException](executor.migrate(ds, after))
      assert(unapproved.getMessage.contains("Approval.Drop(\"C_PARENT\")"), unapproved.getMessage)
      execute(ds, "CREATE VIEW public.child_parents AS SELECT parent_id FROM public.child")
      val blocked = intercept[MigrationException](approved.migrate(ds, after))
      assertEquals(blocked.state, FailureState.RolledBack)
      assertEquals(scalar(ds, "SELECT parent_id FROM public.child"), "1")
      execute(ds, "DROP VIEW public.child_parents")
      assertEquals(approved.migrate(ds, after), MigrationResult(2, MigrationStatus.Applied, 3))
      assertEquals(scalar(ds, "SELECT label FROM public.child"), "kept")
      assertEquals(
        scalar(ds, "SELECT to_regclass('public.parent') IS NULL AND to_regclass('public.child_seq') IS NULL"),
        "t"
      )
      assertEquals(
        scalar(ds, "SELECT statements[2] FROM __hibernate_ddl.schema_history WHERE revision = 2"),
        "DROP TABLE \"public\".\"buddy\", \"public\".\"parent\";"
      )
    }
  }

  test("an operator migrates a refused change by hand and the executor verifies and records it") {
    val shortened = SchemaModel(Vector(users.copy(columns = Vector(login.copy(dataType = SqlType.Varchar(50))))))
    val manual = new JdbcMigrationExecutor(
      PostgreSqlMigrationBackend,
      ExecutionOptions(acceptManualMigration = Some(SchemaFingerprint.of(shortened)))
    )
    withDatabase { ds =>
      fixture(ds)
      val refused = intercept[MigrationException](executor.migrate(ds, shortened))
      assert(refused.getMessage.contains("Changing type of column 'USER_LOGIN'"), refused.getMessage)
      assert(intercept[MigrationException](manual.migrate(
        ds,
        shortened
      )).getMessage.contains("does not match database"))
      execute(ds, "ALTER TABLE public.users ALTER COLUMN username TYPE varchar(50)")
      assertEquals(manual.migrate(ds, shortened), MigrationResult(2, MigrationStatus.ManuallyMigrated, 0))
      assertEquals(executor.migrate(ds, shortened), MigrationResult(2, MigrationStatus.AlreadyApplied, 0))
      assertEquals(
        scalar(ds, "SELECT cardinality(statements) FROM __hibernate_ddl.schema_history WHERE revision = 2"),
        "0"
      )
      assertEquals(scalar(ds, "SELECT username FROM public.users"), "patrick")
    }
  }

  test("a manual migration cannot record a drop or rename that the database does not show") {
    val empty = SchemaModel(Vector.empty)
    def manual(model: SchemaModel) = new JdbcMigrationExecutor(
      PostgreSqlMigrationBackend,
      ExecutionOptions(acceptManualMigration = Some(SchemaFingerprint.of(model)))
    )
    withDatabase { ds =>
      fixture(ds)
      val dropped = intercept[MigrationException](manual(empty).migrate(ds, empty))
      assert(dropped.getMessage.contains("public.users of the previous schema still exist"), dropped.getMessage)
      execute(ds, "CREATE TABLE public.accounts (login_name varchar(100) NOT NULL)")
      val copied = intercept[MigrationException](manual(target).migrate(ds, target))
      assert(copied.getMessage.contains("public.users of the previous schema still exist"), copied.getMessage)
      execute(ds, "DROP TABLE public.users")
      assertEquals(manual(target).migrate(ds, target), MigrationResult(2, MigrationStatus.ManuallyMigrated, 0))
    }
  }

  private val public = Some(SqlIdentifier("public"))
  private val personId = ColumnModel(SchemaId("PEOPLE_ID"), SqlIdentifier("id"), SqlType.BigInt, false)
  private val firstName = ColumnModel(SchemaId("PEOPLE_FIRST"), SqlIdentifier("first_name"), SqlType.Varchar(100))
  private val lastName = ColumnModel(SchemaId("PEOPLE_LAST"), SqlIdentifier("last_name"), SqlType.Varchar(100))
  private val display =
    ColumnModel(SchemaId("PEOPLE_DISPLAY"), SqlIdentifier("Display Name"), SqlType.Varchar(255), false)
  private def people(columns: ColumnModel*) = SchemaModel(Vector(TableModel(
    SchemaId("PEOPLE"),
    QualifiedName(SqlIdentifier("people"), public),
    personId +: columns.toVector,
    Vector(personId.id)
  )))
  private val strange = "O'Brien; DROP TABLE people --"
  private val displayRule = Backfill.fillNulls(
    "people-display-v1",
    display.id,
    BackfillTrigger.BecomesRequired,
    BackfillValue.coalesce(
      BackfillValue.concat(
        BackfillValue.column(firstName.id),
        BackfillValue.literal(" "),
        BackfillValue.column(lastName.id)
      ),
      BackfillValue.column(firstName.id),
      BackfillValue.literal(strange)
    )
  )
  private def withPeople[A](body: DataSource => A): A =
    withDatabase { ds =>
      assertEquals(executor.migrate(ds, people(firstName, lastName)).status, MigrationStatus.Applied)
      execute(ds, "INSERT INTO public.people VALUES (1, 'Ada', 'Lovelace'), (2, 'Grace', NULL), (3, NULL, NULL)")
      body(ds)
    }
  private def displays(ds: DataSource) =
    scalar(ds, "SELECT string_agg(\"Display Name\", '|' ORDER BY id) FROM public.people")

  test("a backfill fills a new required column from other columns and bound constants, then is recorded once") {
    withPeople { ds =>
      val target = people(firstName, lastName, display)
      val result = executor.migrate(ds, target, Vector(displayRule))
      assertEquals(
        result,
        MigrationResult(
          2,
          MigrationStatus.Applied,
          3,
          Vector(BackfillOutcome("people-display-v1", BackfillResult.Executed, Some(3L)))
        )
      )
      assertEquals(displays(ds), s"Ada Lovelace|Grace|$strange")
      assertEquals(
        scalar(
          ds,
          "SELECT attnotnull FROM pg_attribute WHERE attrelid = 'public.people'::regclass " +
            "AND attname = 'Display Name'"
        ),
        "t"
      )
      assertEquals(
        scalar(
          ds,
          "SELECT concat_ws(' ', backfill_id, result, updated_rows, revision, target_column) " +
            "FROM __hibernate_ddl.backfill_history"
        ),
        "people-display-v1 executed 3 2 PEOPLE_DISPLAY"
      )
      assertEquals(
        scalar(ds, "SELECT statements[2] FROM __hibernate_ddl.schema_history WHERE revision = 2"),
        "UPDATE \"public\".\"people\" SET \"Display Name\" = COALESCE((\"first_name\" || CAST(? AS text) || " +
          "\"last_name\"), \"first_name\", CAST(? AS varchar(255))) WHERE \"Display Name\" IS NULL"
      )
      assertEquals(executor.migrate(ds, target, Vector(displayRule)).status, MigrationStatus.AlreadyApplied)
      val changed = Backfill.fillNulls(
        "people-display-v1",
        display.id,
        BackfillTrigger.BecomesRequired,
        BackfillValue.literal("Unknown")
      )
      assert(intercept[MigrationException](executor.migrate(ds, target, Vector(changed))).getMessage
        .contains("was recorded in revision 2 with another definition"))
    }
  }

  test("a column that becomes required keeps its values; only NULL rows are filled") {
    withPeople { ds =>
      val rule =
        Backfill.fillNulls("people-first-v1", firstName.id, BackfillTrigger.BecomesRequired, BackfillValue.literal("?"))
      assertEquals(
        executor.migrate(ds, people(firstName.copy(nullable = false), lastName), Vector(rule)).backfills,
        Vector(BackfillOutcome("people-first-v1", BackfillResult.Executed, Some(1L)))
      )
      assertEquals(scalar(ds, "SELECT string_agg(first_name, '|' ORDER BY id) FROM public.people"), "Ada|Grace|?")
    }
  }

  test("a server that skipped releases fills from columns that the same migration drops afterwards") {
    withPeople { ds =>
      val v3 = people(display)
      val drops = new JdbcMigrationExecutor(
        PostgreSqlMigrationBackend,
        ExecutionOptions(approvals = Set(Approval.Drop(firstName.id), Approval.Drop(lastName.id)))
      )
      assertEquals(drops.migrate(ds, v3, Vector(displayRule)).backfills.map(_.updatedRows), Vector(Some(3L)))
      assertEquals(displays(ds), s"Ada Lovelace|Grace|$strange")
      assertEquals(
        scalar(
          ds,
          "SELECT count(*) FROM pg_attribute WHERE attrelid = 'public.people'::regclass AND attnum > 0 " +
            "AND NOT attisdropped"
        ),
        "2"
      )
    }
  }

  test("a backfill reads a source column under the name a rename in the same migration gives it") {
    withPeople { ds =>
      val renamedFirst = firstName.copy(name = SqlIdentifier("given_name"))
      assertEquals(executor.migrate(ds, people(renamedFirst, lastName, display), Vector(displayRule)).backfills.size, 1)
      assertEquals(displays(ds), s"Ada Lovelace|Grace|$strange")
      assertEquals(scalar(ds, "SELECT string_agg(given_name, '|' ORDER BY id) FROM public.people"), "Ada|Grace")
    }
  }

  test(
    "unique, check and foreign key violations of the filled values roll back the schema, the data and both histories"
  ) {
    val unique = people(firstName, lastName, display).tables.head
    val teamId = ColumnModel(SchemaId("TEAM_ID"), SqlIdentifier("id"), SqlType.BigInt, false)
    val teams =
      TableModel(SchemaId("TEAM"), QualifiedName(SqlIdentifier("teams"), public), Vector(teamId), Vector(teamId.id))
    val team = ColumnModel(SchemaId("PEOPLE_TEAM"), SqlIdentifier("team_id"), SqlType.BigInt, false)
    val member = people(firstName, lastName, team).tables.head
      .copy(foreignKeys = Vector(ForeignKeyModel(Vector(team.id), teams.id, teams.primaryKey)))
    Vector(
      SchemaModel(Vector(unique.copy(uniqueKeys = Vector(UniqueKeyModel(Vector(display.id)))))) ->
        Backfill.fillNulls(
          "people-display-v1",
          display.id,
          BackfillTrigger.BecomesRequired,
          BackfillValue.literal("same")
        ),
      people(firstName, lastName, display.copy(check = Some(ColumnCheck.AllowedValues(Vector("A", "B"))))) ->
        Backfill.fillNulls(
          "people-display-v1",
          display.id,
          BackfillTrigger.BecomesRequired,
          BackfillValue.literal("C")
        ),
      SchemaModel(Vector(member, teams)) ->
        Backfill.fillNulls("people-team-v1", team.id, BackfillTrigger.BecomesRequired, BackfillValue.literal(99L))
    ).foreach { (target, rule) =>
      withPeople { ds =>
        assertEquals(
          intercept[MigrationException](executor.migrate(ds, target, Vector(rule))).state,
          FailureState.RolledBack
        )
        assertEquals(revisions(ds), "1")
        assertEquals(scalar(ds, "SELECT count(*) FROM __hibernate_ddl.backfill_history"), "0")
        assertEquals(
          scalar(
            ds,
            "SELECT count(*) FROM pg_attribute WHERE attrelid = 'public.people'::regclass " +
              "AND attname IN ('Display Name', 'team_id')"
          ),
          "0"
        )
      }
    }
  }

  test("two concurrent server starts record a backfill exactly once; a new table records it as not required") {
    withPeople { ds =>
      val pool = Executors.newFixedThreadPool(2)
      val start = new CountDownLatch(1)
      try
        val runs = Vector.fill(2)(pool.submit(new Callable[MigrationResult]:
          def call(): MigrationResult =
            start.await()
            executor.migrate(ds, people(firstName, lastName, display), Vector(displayRule))))
        start.countDown()
        assertEquals(
          runs.map(_.get(15, TimeUnit.SECONDS).status).toSet,
          Set(MigrationStatus.Applied, MigrationStatus.AlreadyApplied)
        )
        assertEquals(scalar(ds, "SELECT count(*) FROM __hibernate_ddl.backfill_history"), "1")
      finally
        pool.shutdownNow()
        pool.awaitTermination(5, TimeUnit.SECONDS)
    }
    withDatabase { ds =>
      assertEquals(
        executor.migrate(ds, people(firstName, lastName, display), Vector(displayRule)).backfills,
        Vector(BackfillOutcome("people-display-v1", BackfillResult.NotRequiredOnCreation, None))
      )
      assertEquals(scalar(ds, "SELECT result FROM __hibernate_ddl.backfill_history"), "not required on creation")
    }
  }

  test("a backfill history table with another layout is refused, never altered") {
    withDatabase { ds =>
      execute(ds, "CREATE SCHEMA __hibernate_ddl; CREATE TABLE __hibernate_ddl.backfill_history (id text)")
      assert(intercept[MigrationException](executor.migrate(ds, initial)).getMessage.contains("another version"))
    }
  }
