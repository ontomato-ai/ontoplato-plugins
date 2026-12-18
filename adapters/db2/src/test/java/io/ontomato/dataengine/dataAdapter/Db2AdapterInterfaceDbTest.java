package io.ontomato.dataengine.dataAdapter;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import io.ontomato.dataengine.dataAdapter.test.InterfaceReadContract;

class Db2AdapterInterfaceDbTest {

	@Test
	void executesTheInterfaceContractAgainstRealDb2() throws Exception {
		String url = System.getenv("ONTOMATO_TEST_DB2_URL");
		Assumptions.assumeTrue(url != null && !url.isBlank(),
				"ONTOMATO_TEST_DB2_URL is required for the real DB2 Interface test");
		String user = System.getenv("ONTOMATO_TEST_DB2_USER");
		String password = System.getenv("ONTOMATO_TEST_DB2_PASSWORD");
		String suffix = Long.toString(System.nanoTime(), 36);
		String prefix = "i" + suffix.substring(Math.max(0, suffix.length() - 5)) + "_";
		InterfaceReadContract.Fixture fixture = InterfaceReadContract.fixture(prefix);

		try {
			try (Connection seed = DriverManager.getConnection(url, user, password)) {
				try (Statement statement = seed.createStatement()) {
					statement.execute("CREATE TABLE " + fixture.airportClass() + " (\"id\" VARCHAR(40), \""
							+ fixture.airportNameAttr() + "\" VARCHAR(40), \"" + fixture.regionAttr()
							+ "\" VARCHAR(40), \"" + fixture.alertForeignKey() + "\" VARCHAR(40))");
					statement.execute("CREATE TABLE " + fixture.plantClass() + " (\"id\" VARCHAR(40), \""
							+ fixture.plantNameAttr() + "\" VARCHAR(40), \"" + fixture.regionAttr()
							+ "\" VARCHAR(40), \"" + fixture.alertForeignKey() + "\" VARCHAR(40))");
					statement.execute("CREATE TABLE " + fixture.alertClass()
							+ " (\"id\" VARCHAR(40), \"severity\" VARCHAR(40))");
				}
				insertFacility(seed, fixture.airportClass(), fixture.airportNameAttr(), fixture.regionAttr(),
						fixture.alertForeignKey(), "a1", "Alpha", "east", "al_high");
				insertFacility(seed, fixture.airportClass(), fixture.airportNameAttr(), fixture.regionAttr(),
						fixture.alertForeignKey(), "a2", "SecretAirport", "west", "al_low");
				insertFacility(seed, fixture.plantClass(), fixture.plantNameAttr(), fixture.regionAttr(),
						fixture.alertForeignKey(), "p1", "Gamma", "west", "al_high");
				insertFacility(seed, fixture.plantClass(), fixture.plantNameAttr(), fixture.regionAttr(),
						fixture.alertForeignKey(), "p2", "SecretPlant", "east", "al_low");
				try (PreparedStatement insert = seed.prepareStatement(
						"INSERT INTO " + fixture.alertClass() + " (\"id\", \"severity\") VALUES (?, ?)")) {
					insert.setString(1, "al_high");
					insert.setString(2, "high");
					insert.addBatch();
					insert.setString(1, "al_low");
					insert.setString(2, "low");
					insert.addBatch();
					insert.executeBatch();
				}
			}

			DataAdapterConnection connection = new DataAdapterConnection();
			connection.put("url", url);
			connection.put("user", user);
			connection.put("password", password);
			InterfaceReadContract.verify(fixture, model -> new Db2Adapter(connection, model));
		} finally {
			dropTables(url, user, password, fixture.airportClass(), fixture.plantClass(), fixture.alertClass());
		}
	}

	private static void insertFacility(Connection connection, String table, String nameColumn, String regionColumn,
			String alertColumn, String id, String name, String region, String alertId) throws SQLException {
		try (PreparedStatement insert = connection.prepareStatement("INSERT INTO " + table + " (\"id\", \""
				+ nameColumn + "\", \"" + regionColumn + "\", \"" + alertColumn + "\") VALUES (?, ?, ?, ?)")) {
			insert.setString(1, id);
			insert.setString(2, name);
			insert.setString(3, region);
			insert.setString(4, alertId);
			insert.executeUpdate();
		}
	}

	private static void dropTables(String url, String user, String password, String... tables) {
		try (Connection cleanup = DriverManager.getConnection(url, user, password)) {
			for (String table : tables) {
				try (Statement statement = cleanup.createStatement()) {
					statement.execute("DROP TABLE " + table);
				} catch (SQLException ignored) {
					// Best-effort cleanup for disposable integration-test tables.
				}
			}
		} catch (SQLException ignored) {
			// The database may be unavailable after a failed setup; nothing else can be cleaned.
		}
	}
}
