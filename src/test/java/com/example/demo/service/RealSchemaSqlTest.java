package com.example.demo.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * 개발(dev_)·운영(real_)용 SQL이 로컬 정본(local_)과 같은지 확인한다. 파일 이름 = 환경_the_full_order_종류.sql.
 * 실패하면 정본을 고친 뒤 다시 만들지 않은 것 → py -I scripts/real_db/build_real_sql.py
 */
class RealSchemaSqlTest {
	private static final Pattern SCHEMA_WORD = Pattern.compile("\\bthe_full_order\\b");
	private static final Pattern REAL_WORD = Pattern.compile("\\bthe_full_order_real\\b");
	private static final Pattern USE = Pattern.compile("(?m)^USE\\s+(\\w+)\\s*;");

	private static String read(String name) throws Exception {
		return Files.readString(Path.of("ddl-source", name), StandardCharsets.UTF_8);
	}

	private static String toSchema(String text, String schema) {
		return "the_full_order".equals(schema) ? text : SCHEMA_WORD.matcher(text).replaceAll(schema);
	}

	private static void assertOnlySchema(String text, String schema) {
		if ("the_full_order".equals(schema))
			assertThat(REAL_WORD.matcher(text).find()).as("the_full_order_real 이 섞여 있음").isFalse();
		else
			assertThat(SCHEMA_WORD.matcher(text).find()).as("the_full_order 가 남아 있음").isFalse();
		Matcher m = USE.matcher(text);
		int count = 0;
		while (m.find()) {
			assertThat(m.group(1)).isEqualTo(schema);
			count++;
		}
		assertThat(count).isPositive();
	}

	@ParameterizedTest
	@CsvSource({ "dev,the_full_order,ddl", "dev,the_full_order,distribution_ddl", "real,the_full_order_real,ddl",
			"real,the_full_order_real,distribution_ddl" })
	void ddlMatchesCanonical(String env, String schema, String kind) throws Exception {
		String generated = read(env + "_the_full_order_" + kind + ".sql");
		assertThat(generated).startsWith("/*").contains("자동 생성")
				.endsWith(toSchema(read("local_the_full_order_" + kind + ".sql"), schema));
		assertOnlySchema(generated, schema);
	}

	@ParameterizedTest
	@CsvSource({ "dev,the_full_order", "real,the_full_order_real" })
	void seedHasBackdataOnly(String env, String schema) throws Exception {
		String seed = read("local_the_full_order_seed.sql");
		int start = seed.indexOf("/* === BACKDATA START");
		int end = seed.indexOf("/* 테스트 거래처 시나리오용 목록");
		String backdata = toSchema(seed.substring(start, end).stripTrailing(), schema);

		String generated = read(env + "_the_full_order_seed.sql");
		assertThat(generated).contains(backdata).doesNotContain("20250819193455", "TEST_", "tmp_seed");
		assertOnlySchema(generated, schema);
	}
}
