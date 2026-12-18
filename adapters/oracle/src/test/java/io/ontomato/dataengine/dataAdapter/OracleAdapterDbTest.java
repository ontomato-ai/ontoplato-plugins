package io.ontomato.dataengine.dataAdapter;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;

class OracleAdapterDbTest {

	@Test
	void readsPagesAndMarksDefaultTruncationAgainstRealOracle() throws Exception {
		String url = System.getenv("ONTOMATO_TEST_ORACLE_URL");
		Assumptions.assumeTrue(url != null && !url.isBlank(),
				"ONTOMATO_TEST_ORACLE_URL is required for the real Oracle test");
		String user = System.getenv("ONTOMATO_TEST_ORACLE_USER");
		String password = System.getenv("ONTOMATO_TEST_ORACLE_PASSWORD");
		String suffix = Long.toString(System.nanoTime(), 36);
		String table = "ot_" + suffix.substring(Math.max(0, suffix.length() - 8)) + "_lead";

		String previous = System.getProperty("ontomato.dsl.defaultRowLimit");
		try {
			try (Connection seed = DriverManager.getConnection(url, user, password)) {
				try (Statement statement = seed.createStatement()) {
					statement.execute("CREATE TABLE " + table + " (\"id\" VARCHAR2(20), \"region\" VARCHAR2(40), "
							+ "\"notes\" VARCHAR2(100), \"amount\" INT, \"observed_at\" TIMESTAMP)");
				}
				try (PreparedStatement insert = seed.prepareStatement("INSERT INTO " + table
						+ " (\"id\", \"region\", \"notes\", \"amount\", \"observed_at\") VALUES (?, ?, ?, ?, ?)")) {
					for (int i = 1; i <= 4; i++) {
						insert.setString(1, "L" + i);
						insert.setString(2, i % 2 == 0 ? "north" : "east");
						insert.setString(3, "note_" + i);
						insert.setInt(4, i * 10);
						insert.setTimestamp(5, Timestamp.valueOf("2026-01-02 03:04:05"));
						insert.addBatch();
					}
					insert.executeBatch();
				}
			}

			DataAdapterConnection connection = new DataAdapterConnection();
			connection.put("url", url);
			connection.put("user", user);
			connection.put("password", password);
			Map<String, Object> leadClass = Map.of(
					"className", table,
					"attrs", List.of(
							Map.of("name", "id", "type", "varchar", "primaryKey", true, "enable", true),
							Map.of("name", "region", "type", "varchar", "enable", true),
							Map.of("name", "notes", "type", "varchar", "enable", true),
							Map.of("name", "amount", "type", "int", "enable", true),
							Map.of("name", "observed_at", "type", "datetime", "enable", true)));
			Map<String, Object> ontology = Map.of("classDef", List.of(leadClass), "relationship_rule", Map.of());
			OracleAdapter adapter = new OracleAdapter(connection, ontology);

			System.setProperty("ontomato.dsl.defaultRowLimit", "2");
			JSONObject answer = execute(adapter, query(table));
			assertEquals(2, answer.getJSONArray("answer").size());
			assertTrue(answer.getBooleanValue(DslRowLimit.TRUNCATED));
			assertEquals(2, answer.getIntValue(DslRowLimit.ROW_LIMIT));
			assertEquals("L1", answer.getJSONArray("answer").getJSONObject(0).getString("id"));
			assertTrue(answer.getJSONArray("answer").getJSONObject(0).getString("observed_at")
					.startsWith("2026-01-02 03:04:05"));

			System.clearProperty("ontomato.dsl.defaultRowLimit");
			JSONObject page = query(table);
			page.getJSONObject("answer").getJSONArray("steps").getJSONObject(0)
					.getJSONObject("output").put("limit", JSONObject.of("offset", 2, "count", 2));
			JSONObject pageAnswer = execute(adapter, page);
			JSONArray rows = pageAnswer.getJSONArray("answer");
			assertEquals(2, rows.size());
			assertEquals("L3", rows.getJSONObject(0).getString("id"));
			assertEquals("L4", rows.getJSONObject(1).getString("id"));
			assertFalse(pageAnswer.containsKey(DslRowLimit.TRUNCATED));
		} finally {
			if (previous == null) {
				System.clearProperty("ontomato.dsl.defaultRowLimit");
			} else {
				System.setProperty("ontomato.dsl.defaultRowLimit", previous);
			}
			try (Connection cleanup = DriverManager.getConnection(url, user, password);
					Statement statement = cleanup.createStatement()) {
				statement.execute("DROP TABLE " + table);
			} catch (Exception ignored) {
				// Best-effort cleanup for a disposable integration-test table.
			}
		}
	}

	private static JSONObject query(String table) {
		JSONArray outputFields = JSONArray.of(
				JSONObject.of("variable", "l", "field", "id", "as", "id"),
				JSONObject.of("variable", "l", "field", "region", "as", "region"),
				JSONObject.of("variable", "l", "field", "observed_at", "as", "observed_at"));
		return JSONObject.of(
				"problem", "read real Oracle rows",
				"answer", JSONObject.of("steps", JSONArray.of(JSONObject.of(
						"graph", JSONObject.of("patterns", JSONArray.of(JSONObject.of(
								"objects", JSONArray.of(JSONObject.of("idx", 0, "class", table,
										"variable", "l"))))),
						"output", JSONObject.of(
								"to_user", true,
								"fields", outputFields,
								"sort", JSONObject.of("fields", JSONArray.of(
										JSONObject.of("variable", "l", "field", "id", "order", "asc"))))))));
	}

	private static JSONObject execute(OracleAdapter adapter, JSONObject dsl) throws Exception {
		String result = adapter.executeDsl(JSONArray.of(dsl).toJSONString(), "real-oracle",
				DslExecutionMode.OPTIMIZED, new ArrayList<>());
		return JSON.parseArray(result).getJSONObject(0);
	}
}
