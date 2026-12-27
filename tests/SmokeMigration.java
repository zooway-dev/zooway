import org.postgresql.ds.PGSimpleDataSource;
import org.zooway.control.maintenance.ControlDatabaseConfigurationKt;

/** Start only the packaged Flyway migration, including the factory catalog callback. */
class SmokeMigration {
    public static void main(String[] args) {
        PGSimpleDataSource source = new PGSimpleDataSource();
        source.setServerNames(new String[]{"127.0.0.1"});
        source.setPortNumbers(new int[]{Integer.parseInt(args[0])});
        source.setDatabaseName("llm_gateway");
        source.setUser("postgres");
        source.setPassword(System.getenv("POSTGRES_PASSWORD"));
        ControlDatabaseConfigurationKt.migrateControlDatabase(source);
    }
}
