package io.ontomato.dataengine.dataAdapter;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.sql.DriverManager;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.jupiter.api.Test;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;

class OracleAdapterConditionTest {

	private static final Map<String, Object> LEAD_CLASS = Map.of(
			"className", "lead",
			"attrs", List.of(
					Map.of("name", "id", "type", "varchar", "primaryKey", true, "enable", true),
					Map.of("name", "region", "type", "varchar", "enable", true),
					Map.of("name", "owner", "type", "varchar", "enable", true),
					Map.of("name", "supporters", "type", "varchar", "enable", true),
					Map.of("name", "notes", "type", "text", "enable", true),
					Map.of("name", "amount", "type", "int", "enable", true)));

	private static DataAdapter leads() throws Exception {
		DataAdapterConnection connection = new DataAdapterConnection();
		connection.put("url", "jdbc:h2:mem:oracle" + System.nanoTime() + ";MODE=Oracle;DB_CLOSE_DELAY=-1");
		try (Connection c = DriverManager.getConnection(connection.get("url"))) {
			c.createStatement().execute("CREATE TABLE lead (\"id\" VARCHAR(20), \"region\" VARCHAR(40), "
					+ "\"owner\" VARCHAR(20), \"supporters\" VARCHAR(40), \"notes\" CLOB, \"amount\" INT)");
			c.createStatement().execute("INSERT INTO lead VALUES "
					+ "('L1', '华东', '甲', '50%_off', 'long_alpha 50%_detail', 10), "
					+ "('L2', '华北', '乙', 'acb', 'long_beta', 20), "
					+ "('L3', '华南', '丙', 'a_b', 'long_gamma', 30), "
					+ "('L4', NULL, NULL, 'x', NULL, 40)");
		}
		return new OracleAdapter(connection, Map.of("classDef", List.of(LEAD_CLASS), "relationship_rule", Map.of()));
	}

	private static JSONObject leadQuery(JSONObject properties) {
		return leadQueryWithConditions(properties == null ? null : JSONObject.of("properties", properties), null, null);
	}

	private static JSONObject leadQueryWithConditions(JSONObject conditions, JSONObject sort, JSONObject limit) {
		JSONObject object = JSONObject.of("class", "lead", "variable", "l", "idx", 0);
		if (conditions != null) {
			object.put("conditions", conditions);
		}
		JSONObject output = JSONObject.of("fields",
				JSONArray.of(JSONObject.of("variable", "l", "field", "id", "as", "id")));
		if (sort != null) {
			output.put("sort", sort);
		}
		if (limit != null) {
			output.put("limit", limit);
		}
		JSONObject step = new JSONObject();
		step.put("graph", JSONObject.of("patterns", JSONArray.of(JSONObject.of("objects", JSONArray.of(object)))));
		step.put("output", output);
		return JSONObject.of("answer", JSONObject.of("steps", JSONArray.of(step)));
	}

	private static Set<String> ids(DataAdapter adapter, JSONObject dsl) throws Exception {
		String result = DslAdapterExecution.execute(adapter, JSONArray.of(dsl).toJSONString(), "h2", null,
				new ArrayList<>());
		Set<String> out = new TreeSet<>();
		for (Object row : JSON.parseArray(result).getJSONObject(0).getJSONArray("answer")) {
			out.add(((JSONObject) row).getString("id"));
		}
		return out;
	}

	private static JSONObject cond(String json) {
		return JSON.parseObject(json.replace('\'', '"'));
	}

	@Test
	void readQueriesKeepEveryCondition() throws Exception {
		DataAdapter adapter = leads();
		assertEquals(Set.of("L2", "L3"), ids(adapter, leadQuery(cond(
				"{'operator':'logic','not':[{'field':'region','operator':'=','value':'华东'}]}"))));
		assertEquals(Set.of("L3"), ids(adapter, leadQuery(cond("{'operator':'logic','and':[{'operator':'logic','not':["
				+ "{'operator':'logic','or':[{'field':'region','operator':'=','value':'华东'},"
				+ "{'field':'region','operator':'=','value':'华北'}]}]},{'field':'amount','operator':'>','value':5}]}"))));
		assertEquals(Set.of("L2", "L3"), ids(adapter, leadQuery(cond(
				"{'operator':'logic','and':[{'field':'supporters','operator':'like','value':'a_b'}]}"))));
		assertEquals(Set.of("L3"), ids(adapter, leadQuery(cond(
				"{'operator':'logic','and':[{'field':'supporters','operator':'like','value':'a\\\\_b','escape':'\\\\'}]}"))));
		assertEquals(Set.of("L1"), ids(adapter, leadQuery(cond(
				"{'operator':'logic','and':[{'field':'supporters','operator':'like','value':'\\\\%','escape':'\\\\'}]}"))));
		assertEquals(Set.of("L1"), ids(adapter, leadQuery(cond(
				"{'operator':'logic','and':[{'field':'notes','operator':'like','value':'%long_alpha%'}]}"))));
		assertEquals(Set.of("L2", "L3"), ids(adapter, leadQuery(cond(
				"{'operator':'logic','and':[{'field':'notes','operator':'not like','value':'%long_alpha%'}]}"))));
		assertEquals(Set.of("L1"), ids(adapter, leadQuery(cond(
				"{'operator':'logic','and':[{'field':'notes','operator':'like','value':'%50\\\\%_detail%','escape':'\\\\'}]}"))));

		for (String unrenderable : List.of(
				"{'operator':'logic','not':[{'field':'region','operator':'=','value':'华东'},"
						+ "{'field':'region','operator':'=','value':'华北'}]}",
				"{'operator':'logic','and':[{'field':'amount','operator':'like','value':'1'}]}",
				"{'operator':'logic','or':[{'field':'region','operator':'=','value':'华东'},"
						+ "{'field':'region','operator':'regexp','value':'.*'}]}")) {
			assertThrows(DslContractViolationException.class, () -> ids(adapter, leadQuery(cond(unrenderable))),
					unrenderable);
		}
	}

	@Test
	void textConditionFindsRecordsBeyondFirstPageAcrossVarcharAndText() throws Exception {
		DataAdapterConnection connection = new DataAdapterConnection();
		connection.put("url", "jdbc:h2:mem:oracle_page" + System.nanoTime() + ";MODE=Oracle;DB_CLOSE_DELAY=-1");
		try (Connection c = DriverManager.getConnection(connection.get("url"))) {
			c.createStatement().execute("CREATE TABLE lead (\"id\" VARCHAR(20), \"region\" VARCHAR(40), "
					+ "\"owner\" VARCHAR(20), \"supporters\" VARCHAR(40), \"notes\" CLOB, \"amount\" INT)");
			for (int i = 1; i <= 25; i++) {
				String id = String.format("L%02d", i);
				String region = i == 22 ? "target_region" : "region_" + i;
				String notes = i == 24 ? "deep_clob_needle" : "notes_" + i;
				c.createStatement().execute("INSERT INTO lead VALUES ('" + id + "', '" + region
						+ "', 'owner_" + i + "', 'sup_" + i + "', '" + notes + "', " + i + ")");
			}
		}
		DataAdapter adapter = new OracleAdapter(connection,
				Map.of("classDef", List.of(LEAD_CLASS), "relationship_rule", Map.of()));
		JSONObject sort = JSONObject.of("fields",
				JSONArray.of(JSONObject.of("variable", "l", "field", "id", "order", "asc")));
		JSONObject page1 = JSONObject.of("offset", 0, "count", 5);

		assertEquals(Set.of("L22"), ids(adapter, leadQueryWithConditions(
				JSONObject.of("text", JSONObject.of("fields", JSONArray.of("region", "notes"),
						"query", "target_region", "operator", "match", "boost", 1.0)),
				sort, page1)));
		assertEquals(Set.of("L24"), ids(adapter, leadQueryWithConditions(
				JSONObject.of("text", JSONObject.of("fields", JSONArray.of("region", "notes"),
						"query", "deep_clob_needle", "operator", "match", "boost", 1.0)),
				sort, page1)));
		assertEquals(Set.of(), ids(adapter, leadQueryWithConditions(
				JSONObject.of("text", JSONObject.of("fields", JSONArray.of("notes"),
						"query", "target_region", "operator", "match", "boost", 1.0)),
				sort, page1)));
	}

	@Test
	void timeseriesAndUnsupportedTextOptionsAreRejected() throws Exception {
		DataAdapter adapter = leads();
		DslContractViolationException tsErr = assertThrows(DslContractViolationException.class,
				() -> ids(adapter, leadQueryWithConditions(
						JSONObject.of("timeseries", JSONObject.of("properties", JSONObject.of("and",
								JSONArray.of(JSONObject.of("field", "m"))))),
						null, null)));
		assertEquals(DslContractViolationException.Code.UNSUPPORTED_CONSTRUCT,
				tsErr.getViolations().getFirst().getCode());

		for (JSONObject badText : List.of(
				JSONObject.of("fields", JSONArray.of("region"), "query", "华东", "operator", "phrase"),
				JSONObject.of("fields", JSONArray.of("region"), "query", "华东", "operator", "fuzzy"),
				JSONObject.of("fields", JSONArray.of("region"), "query", "华东", "boost", 2.0),
				JSONObject.of("fields", JSONArray.of("region"), "query", "华东", "slop", 1),
				JSONObject.of("fields", new JSONArray(), "query", "华东"))) {
			DslContractViolationException err = assertThrows(DslContractViolationException.class,
					() -> ids(adapter, leadQueryWithConditions(JSONObject.of("text", badText), null, null)),
					badText.toJSONString());
			assertEquals(DslContractViolationException.Code.UNSUPPORTED_CONSTRUCT,
					err.getViolations().getFirst().getCode());
		}
	}

	@Test
	void omittedLimitUsesTheDefaultRowCapAndMarksTruncation() throws Exception {
		String previous = System.getProperty("ontomato.dsl.defaultRowLimit");
		System.setProperty("ontomato.dsl.defaultRowLimit", "2");
		try {
			List<String> mqls = new ArrayList<>();
			String result = leads().executeDsl(JSONArray.of(leadQuery(null)).toJSONString(),
					"h2", null, mqls);
			JSONObject answer = JSON.parseArray(result).getJSONObject(0);
			assertEquals(2, answer.getJSONArray("answer").size());
			assertTrue(answer.getBooleanValue(DslRowLimit.TRUNCATED));
			assertEquals(2, answer.getIntValue(DslRowLimit.ROW_LIMIT));
			assertTrue(answer.getString(DslRowLimit.TRUNCATION_HINT).contains("2 rows"));
			assertTrue(mqls.getFirst().contains("fetch next 3 rows only"), mqls.getFirst());
		} finally {
			if (previous == null) {
				System.clearProperty("ontomato.dsl.defaultRowLimit");
			} else {
				System.setProperty("ontomato.dsl.defaultRowLimit", previous);
			}
		}
	}

	@Test
	void providerMetadataAndSpiRegistrationAreValid() {
		OracleAdapterProvider provider = new OracleAdapterProvider();
		assertEquals("oracle", provider.type());
		assertEquals("Oracle", provider.label());
		assertTrue(provider.requiresJoinFields());
		assertTrue(provider.supportsInterfaceReads());
		assertEquals(List.of("url", "user", "password"), provider.connectionFields());
		assertTrue(new OracleAdapter(null, null).supportsInterfaceReads());
	}

	@Test
	void oracleSplitsAnInListLongerThanOracleAcceptsWithoutChangingTheRows() throws Exception {
		DataAdapter adapter = leads();
		JSONArray owners = new JSONArray();
		for (int i = 0; i < 2500; i++) {
			owners.add("o" + i);
		}
		owners.set(1500, "甲");
		owners.set(2400, "丙");
		JSONObject in = JSONObject.of("field", "owner", "operator", "in", "value", owners);

		List<String> sql = new ArrayList<>();
		String result = adapter.executeDsl(JSONArray.of(leadQuery(JSONObject.of("operator", "logic", "and",
				JSONArray.of(in)))).toJSONString(), "h2", null, sql);
		Set<String> matched = new TreeSet<>();
		for (Object row : JSON.parseArray(result).getJSONObject(0).getJSONArray("answer")) {
			matched.add(((JSONObject) row).getString("id"));
		}
		assertEquals(Set.of("L1", "L3"), matched);
		Matcher lists = Pattern.compile("\"l\"\\.\"owner\" in \\(([^)]*)\\)").matcher(sql.getFirst());
		List<Integer> sizes = new ArrayList<>();
		while (lists.find()) {
			sizes.add(lists.group(1).split(",").length);
		}
		assertEquals(List.of(1000, 1000, 500), sizes);
		assertTrue(sql.getFirst().contains(") or \"l\".\"owner\" in ("), sql.getFirst());
		assertEquals(Set.of("L2"), ids(adapter, leadQuery(JSONObject.of(
				"operator", "logic", "not", JSONArray.of(in)))));
	}
}
