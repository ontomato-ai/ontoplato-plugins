package io.ontomato.dataengine.dataAdapter;

import java.util.List;
import java.util.Map;

import io.ontomato.dataengine.config.DataRagConfig;

public class DmAdapterProvider implements DataAdapterProvider {

	@Override
	public String type() {
		return "dm";
	}

	@Override
	public String label() {
		return "达梦";
	}

	@Override
	public boolean requiresJoinFields() {
		return true;
	}

	@Override
	public boolean supportsInterfaceReads() {
		return true;
	}

	@Override
	public List<String> connectionFields() {
		return List.of("url", "user", "password");
	}

	@Override
	public Map<String, String> connectionExamples() {
		return Map.of("url", "jdbc:dm://host:port/db", "user", "SYSDBA");
	}

	@Override
	public DataAdapter create(DataAdapterConnection connection, DataRagConfig dataRagConfig, Map<String, Object> jsonRule) {
		return new DmAdapter(connection, jsonRule);
	}
}
