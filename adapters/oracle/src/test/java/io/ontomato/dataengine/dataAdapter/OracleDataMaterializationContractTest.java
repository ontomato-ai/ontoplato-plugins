package io.ontomato.dataengine.dataAdapter;

import io.ontomato.dataengine.dataAdapter.test.JdbcDataMaterializationContract;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

class OracleDataMaterializationContractTest {

	private static final String URL = System.getenv("ONTOMATO_TEST_ORACLE_URL");
	private static final String USER = System.getenv("ONTOMATO_TEST_ORACLE_USER");
	private static final String PASSWORD = System.getenv("ONTOMATO_TEST_ORACLE_PASSWORD");

	@Test
	void sharedJdbcMaterializationAndIngestionContract() throws Exception {
		Assumptions.assumeTrue(URL != null && !URL.isBlank(),
				"ONTOMATO_TEST_ORACLE_URL is not set; skipping Oracle materialization contract");
		DataAdapterConnection connection = new DataAdapterConnection();
		connection.put("url", URL);
		connection.put("user", USER);
		connection.put("password", PASSWORD);
		String prefix = "jdm_" + System.nanoTime() + "_";
		JdbcDataMaterializationContract.verify(rule -> new OracleAdapter(connection, rule), prefix);
	}
}
