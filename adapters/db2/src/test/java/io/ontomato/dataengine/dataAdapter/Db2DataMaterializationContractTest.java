package io.ontomato.dataengine.dataAdapter;

import io.ontomato.dataengine.dataAdapter.test.JdbcDataMaterializationContract;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

class Db2DataMaterializationContractTest {

	private static final String URL = System.getenv("ONTOMATO_TEST_DB2_URL");
	private static final String USER = System.getenv("ONTOMATO_TEST_DB2_USER");
	private static final String PASSWORD = System.getenv("ONTOMATO_TEST_DB2_PASSWORD");

	@Test
	void sharedJdbcMaterializationAndIngestionContract() throws Exception {
		Assumptions.assumeTrue(URL != null && !URL.isBlank(),
				"ONTOMATO_TEST_DB2_URL is not set; skipping DB2 materialization contract");
		DataAdapterConnection connection = new DataAdapterConnection();
		connection.put("url", URL);
		connection.put("user", USER);
		connection.put("password", PASSWORD);
		String prefix = "jdm_" + System.nanoTime() + "_";
		JdbcDataMaterializationContract.verify(rule -> new Db2Adapter(connection, rule), prefix);
	}
}
