package io.ontomato.dataengine.dataAdapter;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Map;

import org.junit.jupiter.api.Test;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import io.ontomato.dataengine.dataAdapter.test.InterfaceReadContract;
import io.ontomato.dataengine.dataAdapter.test.SqlInterfaceCompileContract;

class OracleAdapterInterfaceReadTest {

	@Test
	void compilesInterfaceReadsThroughTheSharedSqlContract() throws Exception {
		InterfaceReadContract.Fixture fixture = InterfaceReadContract.fixture("if");
		OracleAdapter adapter = new OracleAdapter(new DataAdapterConnection(), fixture.model());
		SqlInterfaceCompileContract.verify(adapter, fixture);

		var toSql = OracleAdapter.class.getDeclaredMethod(
				"toSql", JSONObject.class, Map.class, DslRowLimit.Tracker.class);
		toSql.setAccessible(true);
		String sql = (String) toSql.invoke(adapter, JSON.parseObject("""
				{"answer":{"steps":[{"graph":{"patterns":[{"objects":[
				  {"idx":0,"variable":"f","class":"Facility"}
				]}]},"output":{"fields":[{"variable":"f","field":"name","as":"name"}]}}]}}
				"""), fixture.model(), new DslRowLimit.Tracker());
		assertFalse(sql.contains(" as \"__if_impl_"), sql);
		assertTrue(sql.contains("\"__if_impl_0\""), sql);
	}

	@Test
	void removesOnlyQuotedAliasAsKeywordsForOracle() throws Exception {
		var normalize = OracleAdapter.class.getDeclaredMethod("oracleInterfaceSql", String.class);
		normalize.setAccessible(true);
		String normalized = (String) normalize.invoke(null,
				"select cast(null as varchar2(4000)) as \"__ontomato_visible_name\" from t as \"__if_impl_0\"");
		assertEquals(
				"select cast(null as varchar2(4000)) \"__ontomato_visible_name\" from t \"__if_impl_0\"",
				normalized);
	}
}
