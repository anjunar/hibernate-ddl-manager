package com.anjunar.hibernateddl.postgresql

import com.anjunar.hibernateddl.core.*
import com.anjunar.hibernateddl.executor.*
import org.postgresql.ds.PGSimpleDataSource
import java.nio.file.{Files, Path}
import java.sql.SQLException
import java.util.concurrent.TimeUnit
import javax.sql.DataSource

class PostgreSqlDumpRestoreSuite extends TestPostgres:
  test("a real custom dump restores checks and history, then migrates once without weakening constraints") {
    val binaries = sys.env.get("HIBERNATE_DDL_TEST_PG_BIN")
    assume(binaries.nonEmpty, "Set HIBERNATE_DDL_TEST_PG_BIN to run the external pg_dump/pg_restore regression")
    val suffix = if sys.props("os.name").toLowerCase.contains("windows") then ".exe" else ""
    val directory = Files.createTempDirectory(Path.of("target").toAbsolutePath, "dump-restore-")
    val dump = directory.resolve("database.dump")
    def run(ds: DataSource, executable: String, args: String*): Unit =
      val postgres = ds.asInstanceOf[PGSimpleDataSource]
      val command = new ProcessBuilder((Vector(Path.of(binaries.get, executable + suffix).toString) ++ args)*)
      command.environment().put("PGHOST", postgres.getServerNames.head)
      command.environment().put("PGPORT", postgres.getPortNumbers.head.toString)
      command.environment().put("PGDATABASE", postgres.getDatabaseName)
      command.environment().put("PGUSER", postgres.getUser)
      Option(postgres.getPassword).foreach(command.environment().put("PGPASSWORD", _))
      val log = directory.resolve(executable + ".log")
      val process = command.redirectErrorStream(true).redirectOutput(log.toFile).start()
      if !process.waitFor(60, TimeUnit.SECONDS) then
        process.destroyForcibly()
        fail(s"$executable timed out")
      assertEquals(process.exitValue(), 0, Files.readString(log))
    val status = ColumnModel(
      SchemaId("DUMP_STATUS"),
      SqlIdentifier("status"),
      SqlType.Varchar(20),
      false,
      check = Some(ColumnCheck.AllowedValues(Vector("NEW", "it's")))
    )
    val table = TableModel(
      SchemaId("DUMP_TABLE"),
      QualifiedName(SqlIdentifier("items"), Some(SqlIdentifier("public"))),
      Vector(status),
      checks = Vector(TableCheck(SqlIdentifier("named_status"), "status IN ('NEW', 'it''s')"))
    )
    val model = SchemaModel(Vector(table))
    val executor = new JdbcMigrationExecutor(PostgreSqlMigrationBackend)
    try
      withDatabase { source =>
        executor.migrate(source, model)
        execute(source, "INSERT INTO public.items(status) VALUES ('NEW'), ('it''s')")
        run(source, "pg_dump", "--format=custom", "--file=" + dump.toString)
        withDatabase { restored =>
          run(
            restored,
            "pg_restore",
            "--exit-on-error",
            "--no-owner",
            "--no-acl",
            "--dbname=" + restored.asInstanceOf[PGSimpleDataSource].getDatabaseName,
            dump.toString
          )
          assertEquals(executor.migrate(restored, model).status, MigrationStatus.AlreadyApplied)
          assertEquals(scalar(restored, "SELECT count(*) FROM __hibernate_ddl.schema_history"), "1")
          assertEquals(scalar(restored, "SELECT count(*) FROM public.items"), "2")
          val report = new JdbcMigrationPreview(PostgreSqlMigrationBackend).preview(restored, model)
          assert(!report.checks.exists(_.status == CheckStatus.Failed), PreviewRendering.text(report))
          intercept[SQLException](execute(restored, "INSERT INTO public.items(status) VALUES ('GONE')"))
          val next = SchemaModel(Vector(table.copy(columns =
            table.columns :+
              ColumnModel(SchemaId("DUMP_NOTE"), SqlIdentifier("note"), SqlType.Text)
          )))
          assertEquals(executor.migrate(restored, next).status, MigrationStatus.Applied)
          assertEquals(executor.migrate(restored, next).status, MigrationStatus.AlreadyApplied)
          assertEquals(scalar(restored, "SELECT count(*) FROM __hibernate_ddl.schema_history"), "2")
          execute(
            restored,
            "ALTER TABLE public.items DROP CONSTRAINT named_status, ADD CONSTRAINT named_status CHECK (status IN ('NEW', 'it''s', 'GONE'))"
          )
          intercept[MigrationException](executor.migrate(restored, next))
        }
      }
    finally
      Vector(dump, directory.resolve("pg_dump.log"), directory.resolve("pg_restore.log")).foreach(Files.deleteIfExists)
      Files.deleteIfExists(directory)
  }
