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
					Map.of("name", "amount", "type", "int", "enable", true)));

	private static DataAdapter leads() throws Exception {
		DataAdapterConnection connection = new DataAdapterConnection();
		connection.put("url", "jdbc:h2:mem:oracle" + System.nanoTime() + ";MODE=Oracle;DB_CLOSE_DELAY=-1");
		try (Connection c = DriverManager.getConnection(connection.get("url"))) {
			c.createStatement().execute("CREATE TABLE lead (\"id\" VARCHAR(20), \"region\" VARCHAR(20), "
					+ "\"owner\" VARCHAR(20), \"supporters\" VARCHAR(40), \"amount\" INT)");
			c.createStatement().execute("INSERT INTO lead VALUES ('L1', '华东', '甲', '50%_off', 10), "
					+ "('L2', '华北', '乙', 'acb', 20), ('L3', '华南', '丙', 'a_b', 30), ('L4', NULL, NULL, 'x', 40)");
		}
		return new OracleAdapter(connection, Map.of("classDef", List.of(LEAD_CLASS), "relationship_rule", Map.of()));
	}

	private static JSONObject leadQuery(JSONObject properties) {
		JSONObject object = JSONObject.of("class", "lead", "variable", "l", "idx", 0);
		if (properties != null) {
			object.put("conditions", JSONObject.of("properties", properties));
		}
		JSONObject step = new JSONObject();
		step.put("graph", JSONObject.of("patterns", JSONArray.of(JSONObject.of("objects", JSONArray.of(object)))));
		step.put("output", JSONObject.of("fields", JSONArray.of(JSONObject.of("variable", "l", "field", "id", "as", "id"))));
		return JSONObject.of("answer", JSONObject.of("steps", JSONArray.of(step)));
	}

	private static Set<String> ids(DataAdapter adapter, JSONObject dsl) throws Exception {
		String result = adapter.executeDsl(JSONArray.of(dsl).toJSONString(), "h2", null, new ArrayList<>());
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
	void providerMetadataAndSpiRegistrationAreValid() {
		OracleAdapterProvider provider = new OracleAdapterProvider();
		assertEquals("oracle", provider.type());
		assertEquals("Oracle", provider.label());
		assertTrue(provider.requiresJoinFields());
		assertEquals(List.of("url", "user", "password"), provider.connectionFields());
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
