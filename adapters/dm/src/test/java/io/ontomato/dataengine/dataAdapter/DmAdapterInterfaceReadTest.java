package io.ontomato.dataengine.dataAdapter;

import org.junit.jupiter.api.Test;

import io.ontomato.dataengine.dataAdapter.test.InterfaceReadContract;
import io.ontomato.dataengine.dataAdapter.test.SqlInterfaceCompileContract;

class DmAdapterInterfaceReadTest {

	@Test
	void compilesInterfaceReadsThroughTheSharedSqlContract() throws Exception {
		InterfaceReadContract.Fixture fixture = InterfaceReadContract.fixture("if");
		DmAdapter adapter = new DmAdapter(new DataAdapterConnection(), fixture.model());
		SqlInterfaceCompileContract.verify(adapter, fixture);
	}
}
