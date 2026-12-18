package io.ontomato.dataengine.dataAdapter;

import org.junit.jupiter.api.Test;

import io.ontomato.dataengine.dataAdapter.test.InterfaceReadContract;
import io.ontomato.dataengine.dataAdapter.test.SqlInterfaceCompileContract;

class Db2AdapterInterfaceReadTest {

	@Test
	void compilesInterfaceReadsThroughTheSharedSqlContract() throws Exception {
		InterfaceReadContract.Fixture fixture = InterfaceReadContract.fixture("if");
		Db2Adapter adapter = new Db2Adapter(new DataAdapterConnection(), fixture.model());
		SqlInterfaceCompileContract.verify(adapter, fixture);
	}
}
