package com.rentrix.rentrixserver.persistence;

import com.rentrix.rentrixserver.config.MigrationPlaceholders;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.sqlite.SQLiteDataSource;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * V25 and V26 (landlord-adds-tenant S3, D-176) on a database with tenancies from before: an owner's pending invite
 * stands at once ({@code ACTIVE}, or {@code ENDED} with its end date, never confirmed), a tenant's pending request
 * keeps waiting, and {@code start_date} takes NULL afterwards.
 */
class TenantContactMigrationTest {
	
	private static final String TENANCY = "insert into tenancies (id, public_id, property_id, landlord_id, tenant_id,"
		+ " start_date, end_date, initial_rent_inr, status, initiated_by, invite_email, created_at, updated_at)"
		+ " values (?, ?, 9007199254740201, 9007199254740100, ?, '2025-01-01', ?, 20000, ?, ?, ?, current_timestamp,"
		+ " current_timestamp)";
	
	@Test
	void ownerInvitesStandAtOnceAndTheStartDateBecomesOptional(@TempDir Path dir) {
		SQLiteDataSource dataSource = new SQLiteDataSource();
		dataSource.setUrl("jdbc:sqlite:" + dir.resolve("v25.db"));
		JdbcTemplate jdbc = new JdbcTemplate(dataSource);
		
		flyway(dataSource, "24").migrate();
		for (long id : new long[] {9007199254740100L, 9007199254740101L}) {
			jdbc.update("insert into users (id, public_id, display_name, status, is_demo, created_at, updated_at) values"
				+ " (?, ?, 'User', 'ACTIVE', false, current_timestamp, current_timestamp)", id,
				"00000000-0000-7000-8000-000000000" + (id - 9007199254740000L));
		}
		jdbc.update("insert into properties (id, public_id, landlord_id, city_code, locality, locality_key, pincode,"
			+ " property_type, status, is_demo, created_at, updated_at) values (9007199254740201,"
			+ " '00000000-0000-7000-8000-000000000201', 9007199254740100, 'BLR', 'Koramangala', 'koramangala', '560034',"
			+ " 'APARTMENT', 'PUBLISHED', false, current_timestamp, current_timestamp)");
		jdbc.update(TENANCY, 1L, "00000000-0000-7000-8000-000000000301", null, null, "PENDING_CONFIRMATION", "LANDLORD",
			"invitee@example.test");
		jdbc.update(TENANCY, 2L, "00000000-0000-7000-8000-000000000302", 9007199254740101L, "2025-06-30",
			"PENDING_CONFIRMATION", "LANDLORD", null);
		jdbc.update(TENANCY, 3L, "00000000-0000-7000-8000-000000000303", 9007199254740101L, null,
			"PENDING_CONFIRMATION", "TENANT", null);
		
		assertThat(flyway(dataSource, "latest").migrate().success).isTrue();
		List<Map<String, Object>> rows = jdbc.queryForList(
			"select id, status, confirmed_at, ended_at, invite_email from tenancies order by id");
		assertThat(rows.get(0)).containsEntry("status", "ACTIVE").containsEntry("confirmed_at", null)
			.containsEntry("ended_at", null).containsEntry("invite_email", "invitee@example.test");
		assertThat(rows.get(1)).containsEntry("status", "ENDED").containsEntry("confirmed_at", null);
		assertThat(rows.get(1).get("ended_at")).isNotNull();
		assertThat(rows.get(2)).containsEntry("status", "PENDING_CONFIRMATION");
		
		jdbc.update("insert into tenancies (id, public_id, property_id, landlord_id, status, initiated_by,"
			+ " tenant_name, invite_phone_hmac, invite_phone_last4, created_at, updated_at) values (4,"
			+ " '00000000-0000-7000-8000-000000000304', 9007199254740201, 9007199254740100, 'ACTIVE', 'LANDLORD',"
			+ " 'Priya', ?, '3210', current_timestamp, current_timestamp)", "a".repeat(64));
		assertThat(jdbc.queryForObject("select start_date from tenancies where id = 4", String.class)).isNull();
		List<String> indexes = jdbc.queryForList("select name from sqlite_master where type = 'index'", String.class);
		assertThat(indexes).contains("ix_tenancies_invite_email", "ix_tenancies_invite_phone", "ix_tenancies_pair");
		List<String> fks = jdbc.queryForList("select \"from\" from pragma_foreign_key_list('tenancies')", String.class);
		assertThat(fks).contains("link_refused_by", "tenant_id", "property_id");
	}
	
	private static Flyway flyway(SQLiteDataSource dataSource, String target) {
		return Flyway.configure()
			.dataSource(dataSource)
			.locations("classpath:db/migration", "classpath:db/vendor/sqlite")
			.placeholders(MigrationPlaceholders.forProduct("SQLite"))
			.target(target)
			.load();
	}
	
}
