package io.ontomato.dataengine.dataAdapter;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Types;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import com.alibaba.fastjson2.JSONWriter.Feature;
import io.ontomato.dataengine.config.DataRagConfig;
import io.ontomato.dataengine.dao.VectorResourceDao;
import io.ontomato.dataengine.service.sys.bean.permission.UserDataPermission;
import io.ontomato.dataengine.util.DslUtil;

import lombok.extern.slf4j.Slf4j;

@Slf4j
public class OracleAdapter extends JdbcDataAdapter {

	private DataAdapterConnection connection;
	private Map<String, Object> jsonRule;

	public OracleAdapter(DataAdapterConnection connection, Map<String, Object> jsonRule) {
		this.connection = connection;
		this.jsonRule = jsonRule;
	}

	@Override
	public boolean supportsInterfaceReads() {
		return true;
	}

	@Override
	public Connection openConnection() throws SQLException {
		return DriverManager.getConnection(
				connection.get("url"),
				connection.get("user"),
				connection.get("password"));
	}

	@Override
	public String executeDsl(String queryJson, String sessionId, DslExecutionMode mode, List<String> generatedMqls) throws Exception {
		JSONObject dsl = JSONArray.parseArray(queryJson).getJSONObject(0);
		SqlDslChecks.requireSupported(dsl, OracleAdapter.class);
		DslRowLimit.Tracker rowLimit = new DslRowLimit.Tracker();
		String sql = toSql(dsl, jsonRule, rowLimit);
		generatedMqls.add(sql);
		JSONArray data = executeSql(sql);
		boolean truncated = rowLimit.defaulted() && data.size() > rowLimit.effectiveLimit();
		if (truncated) {
			data.remove(rowLimit.effectiveLimit());
		}
		JSONArray answers = new JSONArray();
		JSONObject answer = new JSONObject();
		answer.put("answer", data);
		answer.put("mqls", generatedMqls);
		if (truncated) {
			answer.put(DslRowLimit.TRUNCATED, true);
			answer.put(DslRowLimit.ROW_LIMIT, rowLimit.effectiveLimit());
			answer.put(DslRowLimit.TRUNCATION_HINT, DslRowLimit.truncationHint(rowLimit.effectiveLimit()));
			log.warn("[" + sessionId + "] DSL result truncated at the default row limit of "
					+ rowLimit.effectiveLimit());
		}
		answers.add(answer);
		return JSON.toJSONString(answers, Feature.WriteMapNullValue);
	}

	/** Oracle accepts at most 1000 expressions in one IN list (ORA-01795). */
	private static final int MAX_IN_LIST = 1000;

	/** column IN the literals; a longer list is split into IN lists joined by OR, which keeps the same rows. */
	private static String in(String column, List<String> literals) {
		List<String> lists = new ArrayList<>();
		for (int from = 0; from < literals.size(); from += MAX_IN_LIST) {
			lists.add(column + " in (" + String.join(",", literals.subList(from,
					Math.min(from + MAX_IN_LIST, literals.size()))) + ")");
		}
		return lists.size() == 1 ? lists.getFirst() : "(" + String.join(" or ", lists) + ")";
	}

	private String toSql(JSONObject dsl, Map<String, Object> jsonRule, DslRowLimit.Tracker rowLimit) throws Exception {
		try {
			@SuppressWarnings("unchecked")
			List<Map<String, Object>> classDefs = (List<Map<String, Object>>) jsonRule.get("classDef");
			Map<String, Map<String, String>> classAttrTypeMap = new HashMap<>();
			for (Map<String, Object> classDef : classDefs) {
				Map<String, String> attrTypeMap = new HashMap<>();
				@SuppressWarnings("unchecked")
				List<Map<String, Object>> attrDefs = (List<Map<String, Object>>) classDef.get("attrs");
				for (Map<String, Object> attrDef : attrDefs) {
					attrTypeMap.put((String) attrDef.get("name"), (String) attrDef.get("type"));
				}
				classAttrTypeMap.put((String) classDef.get("className"), attrTypeMap);
			}
			SqlInterfaceReadCompiler.registerLogicalTypes(jsonRule, classAttrTypeMap);
			@SuppressWarnings("unchecked")
			Map<String, Object> relationship_rule = (Map<String, Object>) jsonRule.get("relationship_rule");

			JSONArray steps = dsl.getJSONObject("answer").getJSONArray("steps");
			JSONObject firstStep = steps.getJSONObject(0);

			JSONArray objects = firstStep.getJSONObject("graph").getJSONArray("patterns").getJSONObject(0)
					.getJSONArray("objects");
			String subSelectWhere = "";
			Map<Integer, String[]> idxMap = new HashMap<>();
			for (int i = 0; i < objects.size(); i++) {
				JSONObject object = objects.getJSONObject(i);
				String className = object.getString("class");
				String alias = object.getString("variable");
				idxMap.put(object.getInteger("idx"), new String[] { className, alias });
				Map<String, String> attrTypeMap = classAttrTypeMap.get(className);
				String objWhere = "";
				if (object.getJSONObject("conditions") != null) {
					JSONObject conditions = object.getJSONObject("conditions");
					if (conditions.getJSONObject("properties") != null) {
						JSONObject properties = conditions.getJSONObject("properties");
						List<Object[]> queue = new ArrayList<>();
						queue.add(new Object[] { properties, null });
						while (!queue.isEmpty()) {
							Object[] objs = queue.removeFirst();
							JSONObject cond = objs[0] == null ? null : (JSONObject) objs[0];
							String and_or_end = objs[1] == null ? null : (String) objs[1];
							if (cond == null && and_or_end != null) {
								objWhere += and_or_end;
							} else if (cond.getJSONArray("and") != null && cond.getJSONArray("and").size() > 0) {
								objWhere += "(";
								List<Object[]> newQueue = new ArrayList<>();
								JSONArray ands = cond.getJSONArray("and");
								for (int j = 0; j < ands.size(); j++) {
									JSONObject and = ands.getJSONObject(j);
									newQueue.add(new Object[] { and, null });
									if (j < ands.size() - 1) {
										newQueue.add(new Object[] { null, " and " });
									}
								}
								newQueue.add(new Object[] { null, ")" });
								newQueue.addAll(queue);
								queue = newQueue;
							} else if (cond.getJSONArray("or") != null && cond.getJSONArray("or").size() > 0) {
								objWhere += "(";
								List<Object[]> newQueue = new ArrayList<>();
								JSONArray ors = cond.getJSONArray("or");
								for (int j = 0; j < ors.size(); j++) {
									JSONObject or = ors.getJSONObject(j);
									newQueue.add(new Object[] { or, null });
									if (j < ors.size() - 1) {
										newQueue.add(new Object[] { null, " or " });
									}
								}
								newQueue.add(new Object[] { null, ")" });
								newQueue.addAll(queue);
								queue = newQueue;
							} else if (cond.getJSONArray("not") != null && cond.getJSONArray("not").size() > 0) {
								objWhere += "(not (";
								List<Object[]> newQueue = new ArrayList<>();
								newQueue.add(new Object[] { DslGrammarValidator.negated(cond), null });
								newQueue.add(new Object[] { null, "))" });
								newQueue.addAll(queue);
								queue = newQueue;
							} else {
								String attr = cond.getString("field");
								String type = attrTypeMap.get(attr);
								String sqlCond = null;
								if ("=".equals(cond.getString("operator"))
										|| "!=".equals(cond.getString("operator"))) {
									if ("varchar".equals(type)) {
										sqlCond = "\"" + alias + "\".\"" + attr + "\" " + cond.getString("operator")
												+ " '" + cond.getString("value").replace("'", "''") + "'";
									} else if ("int".equals(type) || "long".equals(type) || "double".equals(type)) {
										sqlCond = "\"" + alias + "\".\"" + attr + "\" " + cond.getString("operator")
												+ " " + cond.get("value");
									} else if ("date".equals(type) || "timestamp".equals(type)) {
										sqlCond = "\"" + alias + "\".\"" + attr + "\" " + cond.getString("operator")
												+ " TO_DATE('1970-01-01','YYYY-MM-DD') + (" + cond.getLong("value") + " / 86400)";
									}
								} else if ("like".equals(cond.getString("operator")) && LikePattern.escaped(cond)) {
									if ("varchar".equals(type) || "text".equals(type)) {
										String pattern = LikePattern.of(cond, true).sql("").replace("'", "''");
										sqlCond = "\"" + alias + "\".\"" + attr + "\" like '" + pattern + "' escape '!'";
									}
								} else if ("like".equals(cond.getString("operator"))
										|| "not like".equals(cond.getString("operator"))) {
									if ("varchar".equals(type) || "text".equals(type)) {
										String value = cond.getString("value").replace("'", "''").trim();
										if (!value.startsWith("%") && !value.endsWith("%")) {
											value = "%" + value + "%";
										}
										sqlCond = "\"" + alias + "\".\"" + attr + "\" " + cond.getString("operator")
												+ " '" + value + "'";
									}
								} else if (">".equals(cond.getString("operator"))
										|| ">=".equals(cond.getString("operator"))
										|| "<=".equals(cond.getString("operator"))
										|| "<".equals(cond.getString("operator"))) {
									if ("int".equals(type) || "long".equals(type) || "double".equals(type)) {
										sqlCond = "\"" + alias + "\".\"" + attr + "\" " + cond.getString("operator")
												+ " " + cond.get("value");
									} else if ("date".equals(type) || "timestamp".equals(type)) {
										sqlCond = "\"" + alias + "\".\"" + attr + "\" " + cond.getString("operator")
												+ " TO_DATE('1970-01-01','YYYY-MM-DD') + (" + cond.getLong("value") + " / 86400)";
									}
								} else if ("between".equals(cond.getString("operator"))) {
									JSONArray value = cond.getJSONArray("value");
									if ("int".equals(type) || "long".equals(type) || "double".equals(type)) {
										sqlCond = "(\"" + alias + "\".\"" + attr + "\" >= " + value.get(0)
												+ " and \"" + alias + "\".\"" + attr + "\" <= " + value.get(1) + ")";
									} else if ("date".equals(type) || "timestamp".equals(type)) {
										sqlCond = "(\"" + alias + "\".\"" + attr + "\" >= TO_DATE('1970-01-01','YYYY-MM-DD') + ("
												+ value.getLong(0) + " / 86400) and \"" + alias + "\".\"" + attr
												+ "\" <= TO_DATE('1970-01-01','YYYY-MM-DD') + (" + value.getLong(1) + " / 86400))";
									}
								} else if ("in".equals(cond.getString("operator"))) {
									JSONArray value = cond.getJSONArray("value");
									String column = "\"" + alias + "\".\"" + attr + "\"";
									List<String> literals = new ArrayList<>();
									if ("varchar".equals(type)) {
										for (int j = 0; j < value.size(); j++) {
											literals.add("'" + value.getString(j).replace("'", "''") + "'");
										}
										sqlCond = in(column, literals);
									} else if ("int".equals(type) || "long".equals(type) || "double".equals(type)) {
										for (int j = 0; j < value.size(); j++) {
											literals.add(String.valueOf(value.get(j)));
										}
										sqlCond = in(column, literals);
									} else if ("date".equals(type) || "timestamp".equals(type)) {
										for (int j = 0; j < value.size(); j++) {
											literals.add("TO_DATE('1970-01-01','YYYY-MM-DD') + (" + value.getLong(j) + " / 86400)");
										}
										sqlCond = in(column, literals);
									}
								} else if ("is".equals(cond.getString("operator"))
										|| "is not".equals(cond.getString("operator"))) {
									sqlCond = "\"" + alias + "\".\"" + attr + "\" " + cond.getString("operator") + " null";
								}
								// A condition that cannot be rendered fails the query; dropping it would widen the result.
								if (sqlCond == null) {
									throw new DslContractViolationException(
											DslContractViolationException.Code.UNSUPPORTED_OPERATOR_FOR_TYPE,
											"conditions.properties",
											"operator '" + cond.getString("operator") + "' on field '" + attr
													+ "' of type '" + type + "' is not supported by "
													+ getClass().getSimpleName());
								}
								objWhere += sqlCond;
							}
						}
					}
				}
				if (!"".equals(objWhere)) {
					subSelectWhere += objWhere + " and ";
				}
			}
			if (!"".equals(subSelectWhere)) {
				subSelectWhere = subSelectWhere.substring(0, subSelectWhere.length() - 5);
			}

			String subSelectFrom = "";
			JSONArray relationships = firstStep.getJSONObject("graph").getJSONArray("patterns").getJSONObject(0)
					.getJSONArray("relationship");
			KeyFieldGraphContract.requireSupported(relationships, "relationship");
			if (relationships != null && relationships.size() > 0
					&& SqlInterfaceReadCompiler.usesInterfaceRelationship(jsonRule, objects, relationships)) {
				subSelectFrom = oracleInterfaceSql(SqlInterfaceReadCompiler.interfaceRelationshipFrom(
						jsonRule, objects, relationships, classAttrTypeMap, interfaceDialect()));
			} else if (relationships != null && relationships.size() > 0) {
				Set<Integer> inJoinIdxs = new HashSet<>();
				Set<Integer> inJoinRelIndexes = new HashSet<>();
				List<String> innerJoinSqls = new ArrayList<>();
				List<Set<Integer>> innerJoinClassesList = new ArrayList<>();
				while (true) {
					int inJoinRelCount = inJoinRelIndexes.size();
					for (int i = 0; i < relationships.size(); i++) {
						if (!inJoinRelIndexes.contains(i)) {
							JSONObject relationship = relationships.getJSONObject(i);
							Integer fromIdx = relationship.getInteger("from");
							Integer toIdx = relationship.getInteger("to");
							String[] fromClassAlias = idxMap.get(fromIdx);
							String[] toClassAlias = idxMap.get(toIdx);
							String relationshipName = relationship.getJSONArray("type").getString(0).trim();
							@SuppressWarnings("unchecked")
							Map<String, Object> relationDef = (Map<String, Object>) relationship_rule
									.get(relationshipName);
							String fromField = (String) relationDef.get("fromField");
							String toField = (String) relationDef.get("toField");
							if (inJoinIdxs.isEmpty()) {
								innerJoinSqls.add(fromClassAlias[0] + " \"" + fromClassAlias[1] + "\""
										+ " inner join " + toClassAlias[0] + " \"" + toClassAlias[1] + "\""
										+ " on \"" + fromClassAlias[1] + "\".\"" + fromField
										+ "\" = \"" + toClassAlias[1] + "\".\"" + toField + "\"");
								inJoinIdxs.add(fromIdx);
								inJoinIdxs.add(toIdx);
								Set<Integer> innerJoinClasses = new HashSet<>(inJoinIdxs);
								innerJoinClassesList.add(innerJoinClasses);
								inJoinRelIndexes.add(i);
							} else if (inJoinIdxs.contains(fromIdx) && !inJoinIdxs.contains(toIdx)) {
								innerJoinSqls.add("inner join " + toClassAlias[0] + " \"" + toClassAlias[1] + "\""
										+ " on \"" + fromClassAlias[1] + "\".\"" + fromField
										+ "\" = \"" + toClassAlias[1] + "\".\"" + toField + "\"");
								inJoinIdxs.add(toIdx);
								Set<Integer> innerJoinClasses = new HashSet<>(inJoinIdxs);
								innerJoinClassesList.add(innerJoinClasses);
								inJoinRelIndexes.add(i);
							} else if (!inJoinIdxs.contains(fromIdx) && inJoinIdxs.contains(toIdx)) {
								innerJoinSqls.add("inner join " + fromClassAlias[0] + " \"" + fromClassAlias[1] + "\""
										+ " on \"" + fromClassAlias[1] + "\".\"" + fromField
										+ "\" = \"" + toClassAlias[1] + "\".\"" + toField + "\"");
								inJoinIdxs.add(fromIdx);
								Set<Integer> innerJoinClasses = new HashSet<>(inJoinIdxs);
								innerJoinClassesList.add(innerJoinClasses);
								inJoinRelIndexes.add(i);
							} else if (inJoinIdxs.contains(fromIdx) && inJoinIdxs.contains(toIdx)) {
								Integer innerJoinSqlIndex = null;
								for (int j = 0; j < innerJoinClassesList.size(); j++) {
									Set<Integer> innerJoinClasses = innerJoinClassesList.get(j);
									if (innerJoinClasses.contains(fromIdx) && innerJoinClasses.contains(toIdx)) {
										innerJoinSqlIndex = j;
										break;
									}
								}
								innerJoinSqls.set(innerJoinSqlIndex,
										innerJoinSqls.get(innerJoinSqlIndex) + " and \""
												+ fromClassAlias[1] + "\".\"" + fromField
												+ "\" = \"" + toClassAlias[1] + "\".\"" + toField + "\"");
								inJoinRelIndexes.add(i);
							}
						}
					}
					if (inJoinRelIndexes.size() == relationships.size()
							|| inJoinRelIndexes.size() == inJoinRelCount) {
						break;
					}
				}
				for (String innerJoinSql : innerJoinSqls) {
					subSelectFrom += innerJoinSql + "\n";
				}
			} else {
				JSONObject object = objects.getJSONObject(0);
				subSelectFrom = oracleInterfaceSql(SqlInterfaceReadCompiler.objectFrom(
						jsonRule,
						object.getString("class"),
						object.getString("variable"),
						SqlInterfaceReadCompiler.rowPermissions(object),
						classAttrTypeMap,
						interfaceDialect()));
			}

			String subSelectSelect = "";
			JSONArray outputFields = firstStep.getJSONObject("output").getJSONArray("fields");
			Map<String, String> classByVariable = new HashMap<>();
			for (String[] classAndAlias : idxMap.values()) {
				classByVariable.put(classAndAlias[1], classAndAlias[0]);
			}
			Set<String> groupedFields = new HashSet<>();
			if (firstStep.getJSONObject("output").getJSONObject("group_by") != null) {
				JSONObject groupBy = firstStep.getJSONObject("output").getJSONObject("group_by");
				if (groupBy.getJSONArray("fields") != null) {
					for (Object value : groupBy.getJSONArray("fields")) {
						JSONObject grouped = (JSONObject) value;
						groupedFields.add(grouped.getString("variable") + "\0" + grouped.getString("field"));
					}
				}
			}
			for (int i = 0; i < outputFields.size(); i++) {
				JSONObject field = outputFields.getJSONObject(i);
				String variable = field.getString("variable");
				String fieldName = field.getString("field");
				if ((field.getString("function") == null || field.getString("function").isBlank())
						&& !groupedFields.contains(variable + "\0" + fieldName)
						&& !fieldName.startsWith("__ontomato_")
						&& SqlInterfaceReadCompiler.isInterfaceAttribute(
								jsonRule, classByVariable.get(variable), fieldName)) {
					fieldName = "__ontomato_visible_" + fieldName;
				}
				String colSql = (field.getBoolean("distinct") != null && field.getBoolean("distinct") ? "distinct "
						: "")
						+ "\"" + variable + "\".\"" + fieldName + "\"";
				if (field.getString("function") != null) {
					colSql = field.getString("function") + "(" + colSql + ")";
				}
				colSql += " as \"" + field.getString("as") + "\"";
				subSelectSelect += colSql + (i == outputFields.size() - 1 ? "" : ",");
			}

			String subSelectSql = "select \n"
					+ "    " + subSelectSelect + "\n"
					+ "from \n"
					+ "    " + subSelectFrom + "\n"
					+ ("".equals(subSelectWhere) ? "" : "where\n    " + subSelectWhere);

			if (steps.size() == 1) {
				subSelectSql = appendGroupByHaving(firstStep, subSelectSql, null);
				subSelectSql = appendOrderBy(firstStep, subSelectSql);
				subSelectSql = appendOffsetFetch(firstStep, subSelectSql, rowLimit);
				return subSelectSql;
			} else {
				JSONObject secondStep = steps.getJSONObject(1);
				String tmpClassAs = secondStep.getJSONObject("graph").getJSONArray("patterns").getJSONObject(0)
						.getJSONArray("objects").getJSONObject(0).getString("variable");
				JSONArray secondOutputFields = secondStep.getJSONObject("output").getJSONArray("fields");
				String select = "";
				for (int i = 0; i < secondOutputFields.size(); i++) {
					JSONObject field = secondOutputFields.getJSONObject(i);
					String colSql = "";
					if (field.getString("variable") != null) {
						colSql = (field.getBoolean("distinct") != null && field.getBoolean("distinct") ? "distinct "
								: "")
								+ "\"" + tmpClassAs + "\".\"" + field.getString("field") + "\"";
						if (field.getString("function") != null) {
							colSql = field.getString("function") + "(" + colSql + ")";
						}
					} else {
						colSql = field.getString("field");
						if (field.getBoolean("distinct") != null && field.getBoolean("distinct")) {
							colSql = "distinct " + colSql;
						}
						if (field.getString("function") != null) {
							colSql = field.getString("function") + "(" + colSql + ")";
						}
					}
					colSql += " as \"" + field.getString("as") + "\"";
					select += colSql + (i == secondOutputFields.size() - 1 ? "" : ",");
				}
				String sql = "select\n"
						+ "    " + select + "\n"
						+ "from (\n"
						+ subSelectSql + "\n"
						+ ") \"" + tmpClassAs + "\"";

				sql = appendGroupByHaving(secondStep, sql, tmpClassAs);
				sql = appendOrderBy(secondStep, sql);
				sql = appendOffsetFetch(secondStep, sql, rowLimit);
				return sql;
			}
		} catch (DslContractViolationException e) {
			// located and actionable: passed through unchanged, as the other SQL adapters do
			log.warn(e.getMessage());
			throw e;
		} catch (Exception e) {
			log.error(e.getMessage(), e);
			throw new Exception("Failed to convert DSL to SQL");
		}
	}

	private String appendGroupByHaving(JSONObject step, String sql, String tmpClassAs) {
		if (step.getJSONObject("output").getJSONObject("group_by") == null) {
			return sql;
		}
		JSONObject groupBy = step.getJSONObject("output").getJSONObject("group_by");
		if (groupBy.getJSONArray("fields") != null && groupBy.getJSONArray("fields").size() > 0) {
			sql += "\ngroup by\n    ";
			for (int i = 0; i < groupBy.getJSONArray("fields").size(); i++) {
				JSONObject field = groupBy.getJSONArray("fields").getJSONObject(i);
				if (tmpClassAs != null) {
					sql += "\"" + tmpClassAs + "\".\"" + field.getString("field") + "\"";
				} else {
					sql += "\"" + field.getString("variable") + "\".\"" + field.getString("field") + "\"";
				}
				sql += (i == groupBy.getJSONArray("fields").size() - 1 ? "" : ",");
			}
			if (groupBy.getJSONArray("having") != null && groupBy.getJSONArray("having").size() > 0) {
				sql += "\nhaving\n    ";
				for (int i = 0; i < groupBy.getJSONArray("having").size(); i++) {
					JSONObject havingCond = groupBy.getJSONArray("having").getJSONObject(i);
					String ref = tmpClassAs != null
							? "\"" + tmpClassAs + "\".\"" + havingCond.getString("field") + "\""
							: (havingCond.getBoolean("distinct") != null && havingCond.getBoolean("distinct")
									? "distinct "
									: "")
									+ " \"" + havingCond.getString("variable") + "\".\""
									+ havingCond.getString("field") + "\"";
					sql += havingCond.getString("function") + "(" + ref
							+ ") " + havingCond.getString("operator") + " " + havingCond.get("value")
							+ (i == groupBy.getJSONArray("having").size() - 1 ? "" : " and ");
				}
			}
		}
		return sql;
	}

	private String appendOrderBy(JSONObject step, String sql) {
		JSONObject output = step.getJSONObject("output");
		JSONObject orderBy = output.getJSONObject("sort");
		if (orderBy == null) {
			return sql;
		}
		JSONArray fields = output.getJSONArray("fields");
		if (orderBy.getJSONArray("fields") != null && orderBy.getJSONArray("fields").size() > 0) {
			sql += "\norder by\n    ";
			for (int i = 0; i < orderBy.getJSONArray("fields").size(); i++) {
				JSONObject order = orderBy.getJSONArray("fields").getJSONObject(i);
				String variable = order.getString("variable");
				String field = order.getString("field");
				boolean outputAlias = fields.stream().anyMatch(projection -> field.equals(((JSONObject) projection).getString("as")));
				sql += (variable == null || outputAlias ? "" : "\"" + variable + "\".")
						+ "\"" + field + "\" "
						+ ("desc".equals(order.getString("order")) ? "desc" : "")
						+ (i == orderBy.getJSONArray("fields").size() - 1 ? "" : ",");
			}
		}
		return sql;
	}

	private String appendOffsetFetch(JSONObject step, String sql, DslRowLimit.Tracker rowLimit) {
		JSONObject limit = step.getJSONObject("output").getJSONObject("limit");
		int offset = 0;
		int count;
		if (limit == null) {
			int cap = DslRowLimit.defaultRowLimit();
			count = cap + 1;
			rowLimit.terminalLimit(cap, true);
		} else {
			Integer requestedOffset = limit.getInteger("offset");
			offset = requestedOffset == null ? 0 : requestedOffset;
			count = limit.getInteger("count");
			rowLimit.terminalLimit(count, false);
		}
		sql += "\noffset " + offset + " rows fetch next " + count + " rows only";
		return sql;
	}

	@Override
	public String getSampleDataFileName(String sampleDataDirName, String className) {
		return "conf/" + sampleDataDirName + "/" + className + ".json";
	}

	@Override
	public String querySampleDataByClassName(String className, List<String> attrs) {
		try {
			String select = "";
			for (int i = 0; i < attrs.size(); i++) {
				select += attrs.get(i);
				if (i < attrs.size() - 1) {
					select += ", ";
				}
			}
			String sql = "select " + select + " from " + className + " fetch first 1 rows only";
			JSONArray data = executeSql(sql);
			if (data.size() > 0) {
				JSONObject datum = data.getJSONObject(0);
				Set<String> keys = datum.keySet();
				for (String key : keys) {
					Object value = datum.get(key);
					if (value != null && value instanceof String) {
						String str = (String) value;
						if (str.length() > 100) {
							datum.put(key, str.substring(0, 100) + "...");
						}
					}
				}
				return datum.toString();
			} else {
				return className + " class has no data";
			}
		} catch (Exception e) {
			log.error(e.getMessage(), e);
			return "Failed to get sample data for class [" + className + "]";
		}
	}

	private static final DateTimeFormatter TEMPORAL_TEXT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

	private static boolean isTemporalColumn(int sqlType) {
		return sqlType == Types.DATE || sqlType == Types.TIME || sqlType == Types.TIMESTAMP
				|| sqlType == Types.TIME_WITH_TIMEZONE || sqlType == Types.TIMESTAMP_WITH_TIMEZONE;
	}

	private static Object temporalValue(ResultSet rs, int i, int sqlType) throws SQLException {
		try {
			switch (sqlType) {
				case Types.DATE: {
					LocalDate value = rs.getObject(i, LocalDate.class);
					return value == null ? null : value.toString();
				}
				case Types.TIME: {
					LocalTime value = rs.getObject(i, LocalTime.class);
					return value == null ? null : value.toString();
				}
				case Types.TIMESTAMP: {
					LocalDateTime value = rs.getObject(i, LocalDateTime.class);
					return value == null ? null : value.format(TEMPORAL_TEXT);
				}
				default: {
					OffsetDateTime value = rs.getObject(i, OffsetDateTime.class);
					return value == null ? null : value.toString();
				}
			}
		} catch (SQLException e) {
			return rs.getString(i);
		}
	}

	private JSONArray executeSql(String sql) throws Exception {
		Connection conn = null;
		PreparedStatement pst = null;
		ResultSet rs = null;
		try {
			JSONArray rows = new JSONArray();
			conn = openConnection();
			pst = conn.prepareStatement(sql);
			rs = pst.executeQuery();
			ResultSetMetaData meta = rs.getMetaData();
			while (rs.next()) {
				JSONObject row = new JSONObject();
				for (int i = 1; i <= meta.getColumnCount(); i++) {
					String label = meta.getColumnLabel(i);
					if (isTemporalColumn(meta.getColumnType(i))) {
						row.put(label, temporalValue(rs, i, meta.getColumnType(i)));
					} else {
						row.put(label, rs.getObject(i));
					}
				}
				rows.add(row);
			}
			return rows;
		} catch (Exception e) {
			throw e;
		} finally {
			if (rs != null) {
				try { rs.close(); } catch (Exception e) { log.error(e.getMessage(), e); }
			}
			if (pst != null) {
				try { pst.close(); } catch (Exception e) { log.error(e.getMessage(), e); }
			}
			if (conn != null) {
				try { conn.close(); } catch (Exception e) { log.error(e.getMessage(), e); }
			}
		}
	}

	@Override
	public void validatePrimaryKeyName(String attrName) throws Exception {
	}

	@Override
	public String sandboxClassName(String sandboxId, String className) {
		return sandboxId + className;
	}

	@Override
	public String sandboxObjectId(String sandboxId, String objectId) {
		return objectId;
	}

	private static String quotedIdentifier(String identifier) {
		return "\"" + identifier.replace("\"", "\"\"") + "\"";
	}

	private static String stringLiteral(String value) {
		return "'" + value.replace("'", "''") + "'";
	}

	private static String oracleInterfaceSql(String sql) {
		// Oracle rejects AS before quoted table aliases. Column aliases may omit it too, while CAST(... AS type) keeps it.
		return sql.replace(" as \"", " \"");
	}

	private SqlInterfaceReadCompiler.Dialect interfaceDialect() {
		return new SqlInterfaceReadCompiler.Dialect() {
			@Override
			public String quoteIdentifier(String identifier) {
				return quotedIdentifier(identifier);
			}

			@Override
			public String physicalIdentifier(String identifier) {
				return quotedIdentifier(identifier);
			}

			@Override
			public String tableName(String className) {
				return className;
			}

			@Override
			public String stringLiteral(String value) {
				return OracleAdapter.stringLiteral(value);
			}

			@Override
			public String booleanLiteral(Object value) {
				return Boolean.TRUE.equals(value) ? "1" : "0";
			}

			@Override
			public String nullLiteral(String type) {
				return switch (type == null ? "" : type) {
					case "varchar", "text", "vector" -> "cast(null as varchar2(4000))";
					case "int", "long", "float", "double" -> "cast(null as number)";
					case "boolean" -> "cast(null as number(1))";
					case "date" -> "cast(null as date)";
					case "datetime", "timestamp" -> "cast(null as timestamp)";
					default -> "null";
				};
			}

			@Override
			public String junctionTable(OntologyRelation relation) {
				throw new DslContractViolationException(
						DslContractViolationException.Code.UNSUPPORTED_CONSTRUCT,
						"relationship[" + relation.name() + "]",
						"Oracle Interface relationships require a key-field relationship");
			}
		};
	}

	private UnsupportedDataAdapterOperationException unsupported(String operation) {
		return new UnsupportedDataAdapterOperationException("Oracle", operation);
	}

	@Override
	public void createNamespace(String namespace) {
		throw unsupported("createNamespace");
	}

	@Override
	public void truncateNamespace(String namespace) {
		throw unsupported("truncateNamespace");
	}

	@Override
	public void dropNamespace(String namespace) {
		throw unsupported("dropNamespace");
	}

	@Override
	public void createClass(String namespace, Map<String, Object> classDef) {
		throw unsupported("createClass");
	}

	@Override
	public void createEdgeType(String namespace, String edgeName) {
		throw unsupported("createEdgeType");
	}

	@Override
	public void insertObjects(String namespace, Map<String, Object> classDef, JSONArray objs) throws Exception {
		throw unsupported("insertObjects");
	}

	@Override
	public void updateObjects(String namespace, Map<String, Object> classDef, JSONObject setValues, JSONObject where)
			throws Exception {
		throw unsupported("updateObjects");
	}

	@Override
	public void deleteObjects(String namespace, Map<String, Object> classDef, JSONObject where) throws Exception {
		throw unsupported("deleteObjects");
	}

	@Override
	public void createEdge(String namespace, String relationName, String sourceClassName, String sourceObjId,
			String targetClassName, String targetObjId) throws Exception {
		throw unsupported("createEdge");
	}

	@Override
	public void deleteEdge(String namespace, String relationName, String sourceClassName, String sourceObjId,
			String targetClassName, String targetObjId) throws Exception {
		throw unsupported("deleteEdge");
	}

	@Override
	public JSONArray queryVectorAttr(Map<String, Object> classDef, String attrName, String objectId) throws Exception {
		String fullClassName = (String) classDef.get("className");
		String pk = DslUtil.getPrimaryKey(classDef);
		String sql = "select " + attrName + " from " + fullClassName + " where " + pk + " = '" + objectId.replace("'", "''") + "'";
		JSONArray rows = executeSql(sql);
		if (rows == null || rows.isEmpty()) {
			throw new IllegalArgumentException("Object " + objectId + " of class " + fullClassName + " does not exist");
		}
		Object value = rows.getJSONObject(0).get(attrName);
		return DslUtil.parseVectorAttr(value);
	}

	@Override
	public Map<String, Object> query(JSONObject dsl, String sandboxId, String domainId,
			VectorResourceDao vectorResourceDao, DataRagConfig dataRagConfig, UserDataPermission permission) throws Exception {
		throw unsupported("query");
	}
}
