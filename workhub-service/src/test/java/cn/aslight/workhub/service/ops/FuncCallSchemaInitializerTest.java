package cn.aslight.workhub.service.ops;

import cn.aslight.workhub.dao.ops.FuncCallSqlMapper;
import cn.aslight.workhub.model.ops.FuncCallSqlEntity;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/** REQ-05dcedce：内置 SQL 模板启动同步——内容仍由系统写入的行刷成新种子，页面维护过的不动。 */
class FuncCallSchemaInitializerTest {
    private final DataSource dataSource = mock(DataSource.class);
    private final FuncCallSqlMapper mapper = mock(FuncCallSqlMapper.class);
    private final FuncCallSqlSeeds.Seed seed = AccountingIntegrityCatalog.seeds().getFirst();
    private final LocalDateTime inserted = LocalDateTime.of(2026, 11, 19, 13, 0, 1);

    @BeforeEach
    void tablesExist() throws Exception {
        Connection connection = mock(Connection.class);
        DatabaseMetaData metaData = mock(DatabaseMetaData.class);
        ResultSet tables = mock(ResultSet.class);
        when(tables.next()).thenReturn(true);
        when(metaData.getTables(any(), any(), any(), any())).thenReturn(tables);
        when(connection.getMetaData()).thenReturn(metaData);
        when(connection.getCatalog()).thenReturn("workhub");
        when(dataSource.getConnection()).thenReturn(connection);
    }

    private FuncCallSqlEntity row(long id, String remark, String sql, LocalDateTime updatedAt) {
        FuncCallSqlEntity entity = new FuncCallSqlEntity();
        entity.setId(id);
        entity.setSqlCode(seed.sqlCode());
        entity.setRemark(remark);
        entity.setSqlTemplate(sql);
        entity.setCreatedAt(inserted);
        entity.setUpdatedAt(updatedAt);
        return entity;
    }

    private FuncCallSchemaInitializer initializer() {
        return new FuncCallSchemaInitializer(dataSource, mapper);
    }

    @Test
    void refreshesInitialSeedThatWasNeverUpdated() {
        when(mapper.findByCode(seed.sqlCode())).thenReturn(row(7, FuncCallSqlSeeds.SEED_REMARK, "old text", inserted));

        initializer().ensureInitialized();

        verify(mapper).refreshSeedTemplate(eq(7L), eq(seed.sqlTemplate()),
                eq(FuncCallSchemaInitializer.syncedRemark(seed.sqlTemplate())));
        verify(mapper, never()).updateSqlTemplate(anyLong(), anyString());
    }

    @Test
    void refreshesAgainWhenTheStoredFingerprintMatchesTheStoredText() {
        String previousSeed = "previous seed text";
        when(mapper.findByCode(seed.sqlCode())).thenReturn(row(8, FuncCallSchemaInitializer.syncedRemark(previousSeed),
                previousSeed, inserted.plusDays(1)));

        initializer().ensureInitialized();

        verify(mapper).refreshSeedTemplate(eq(8L), eq(seed.sqlTemplate()), anyString());
    }

    @Test
    void keepsTemplateEditedOnThePageEvenWhenRemarkIsUnchanged() {
        when(mapper.findByCode(seed.sqlCode())).thenReturn(row(9, FuncCallSqlSeeds.SEED_REMARK, "edited by user",
                inserted.plusDays(2)));

        initializer().ensureInitialized();

        verify(mapper, never()).refreshSeedTemplate(anyLong(), anyString(), anyString());
    }

    @Test
    void keepsTemplateWhoseTextNoLongerMatchesItsFingerprint() {
        String previousSeed = "previous seed text";
        when(mapper.findByCode(seed.sqlCode())).thenReturn(row(10, FuncCallSchemaInitializer.syncedRemark(previousSeed),
                "edited after sync", inserted.plusDays(1)));

        initializer().ensureInitialized();

        verify(mapper, never()).refreshSeedTemplate(anyLong(), anyString(), anyString());
    }

    @Test
    void sameTextIsLeftAloneAndMissingRowsAreOnlyInserted() {
        when(mapper.findByCode(seed.sqlCode())).thenReturn(row(11, FuncCallSqlSeeds.SEED_REMARK, seed.sqlTemplate(),
                inserted.plusDays(3)));

        initializer().ensureInitialized();

        verify(mapper, never()).refreshSeedTemplate(anyLong(), anyString(), anyString());
        // 其余种子在库里不存在：只补缺
        verify(mapper, atLeastOnce()).insert(any(FuncCallSqlEntity.class));
    }

    @Test
    void holdsSystemContentRecognisesBothForms() {
        String text = "abc";
        assertTrue(FuncCallSchemaInitializer.holdsSystemContent(row(1, FuncCallSqlSeeds.SEED_REMARK, text, inserted)));
        assertFalse(FuncCallSchemaInitializer.holdsSystemContent(row(2, FuncCallSqlSeeds.SEED_REMARK, text, inserted.plusSeconds(1))));
        assertTrue(FuncCallSchemaInitializer.holdsSystemContent(row(3, FuncCallSchemaInitializer.syncedRemark(text), text, inserted.plusSeconds(1))));
        assertFalse(FuncCallSchemaInitializer.holdsSystemContent(row(4, FuncCallSchemaInitializer.syncedRemark(text), "changed", inserted)));
        assertFalse(FuncCallSchemaInitializer.holdsSystemContent(row(5, "业务监测配置：自定义规则", text, inserted)));
        FuncCallSqlEntity noRemark = row(6, null, text, inserted);
        noRemark.setCreatedAt(null);
        assertFalse(FuncCallSchemaInitializer.holdsSystemContent(noRemark));
    }
}
