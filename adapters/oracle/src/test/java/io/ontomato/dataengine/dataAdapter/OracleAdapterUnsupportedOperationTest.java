package io.ontomato.dataengine.dataAdapter;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;

class OracleAdapterUnsupportedOperationTest {

	private final OracleAdapter adapter = new OracleAdapter(null, null);

    @Test
    void sandboxPermissionIsUnsupportedWithoutOpeningAConnection() {
        org.junit.jupiter.api.Assertions.assertFalse(adapter.supportsWriteActions());
        org.junit.jupiter.api.Assertions.assertFalse(adapter.supportsSandbox());
        org.junit.jupiter.api.Assertions.assertEquals("unsupported", adapter.probeSandboxPermission("dep001").status());
    }

	@Test
	void unsupportedOperationsThrow() {
		assertThrowsUnsupported(() -> adapter.createNamespace("ns"), "createNamespace");
		assertThrowsUnsupported(() -> adapter.truncateNamespace("ns"), "truncateNamespace");
		assertThrowsUnsupported(() -> adapter.dropNamespace("ns"), "dropNamespace");
		assertThrowsUnsupported(() -> adapter.createClass("ns", Map.of()), "createClass");
		assertThrowsUnsupported(() -> adapter.createEdgeType("ns", "edge"), "createEdgeType");
		assertThrowsUnsupported(() -> adapter.insertObjects("ns", Map.of(), new JSONArray()), "insertObjects");
		assertThrowsUnsupported(() -> adapter.updateObjects("ns", Map.of(), new JSONObject(), new JSONObject()), "updateObjects");
		assertThrowsUnsupported(() -> adapter.deleteObjects("ns", Map.of(), new JSONObject()), "deleteObjects");
		assertThrowsUnsupported(() -> adapter.createEdge("ns", "rel", "c1", "o1", "c2", "o2"), "createEdge");
		assertThrowsUnsupported(() -> adapter.deleteEdge("ns", "rel", "c1", "o1", "c2", "o2"), "deleteEdge");
		assertThrowsUnsupported(() -> adapter.query(new JSONObject(), "s", "d", null, null), "query");
	}

    @Test void unknownWriteConditionsAlsoThrow() throws Exception {
        var where = JSONObject.of("field", "id", "operator", "unknown", "value", "p");
        assertThrows(UnsupportedDataAdapterOperationException.class, () -> adapter.deleteObjects(null, Map.of(), where));
        assertThrows(UnsupportedDataAdapterOperationException.class, () -> adapter.updateObjects(null, Map.of(), new JSONObject(), where));
    }


	@Test
	void orderByUsesTheAggregateOutputAliasEvenWithAVariable() throws Exception {
		var ontology = Map.<String, Object>of("classDef", List.of(Map.of(
				"className", "item", "attrs", List.of(Map.of("name", "id", "type", "varchar")))),
				"relationship_rule", Map.of());
		var dsl = JSONObject.parseObject("""
				{"answer":{"steps":[
				  {"graph":{"patterns":[{"objects":[{"idx":0,"class":"item","variable":"i"}]}]},
				   "output":{"to_user":false,"save_table":"details","fields":[{"variable":"i","field":"id","as":"item_id"}]}},
				  {"graph":{"patterns":[{"objects":[{"idx":0,"class":"details","variable":"t"}]}]},
				   "output":{"to_user":true,"fields":[{"variable":"t","field":"item_id","function":"count","as":"item_count"}],
				     "sort":{"fields":[{"variable":"t","field":"item_count","order":"desc"}]}}}
				]}}
				""");
		var rowLimit = new DslRowLimit.Tracker();
		var toSql = OracleAdapter.class.getDeclaredMethod("toSql", JSONObject.class, Map.class, DslRowLimit.Tracker.class);
		toSql.setAccessible(true);
		String sql = (String) toSql.invoke(adapter, dsl, ontology, rowLimit);
		assertTrue(sql.contains("order by\n    \"item_count\" desc"), sql);
		assertTrue(sql.contains("fetch next"), sql);
	}

	private void assertThrowsUnsupported(org.junit.jupiter.api.function.Executable exec, String op) {
		assertThrows(UnsupportedDataAdapterOperationException.class, exec, op);
	}
}
