package cn.aslight.workhub.service.ops;

import cn.aslight.workhub.dao.ops.SystemAlertScopeIngestionMapper;
import cn.aslight.workhub.model.ops.*;
import org.junit.jupiter.api.Test;
import java.time.*;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

/** 采集入口按范围自己的来源类型选读取实现（REQ-ac608c0d）；ELK、LTS 在这里都是替身，真实读取由各自的客户端测试覆盖。 */
class ElkSystemAlertCollectorTest {
    @Test void disabledSourceDoesNotClaimOrRead() {
        var elk=mock(SystemAlertLogSource.class); var mapper=mock(SystemAlertScopeIngestionMapper.class); var store=mock(SystemAlertCollectionStore.class);
        var scope=scope(); prepare(mapper,scope); enable(elk,"ELK",false,10,30);
        collector(List.of(elk),mapper,store).collect();
        verify(elk,never()).readErrorPage(any(),any(),any(),any(),any(),any()); verifyNoInteractions(store);
    }
    @Test void queriesFrozenClaimAndCommitsPage() {
        var elk=mock(SystemAlertLogSource.class); var mapper=mock(SystemAlertScopeIngestionMapper.class); var store=mock(SystemAlertCollectionStore.class);
        var scope=scope(); prepare(mapper,scope); enable(elk,"ELK",true,10,30); var claim=claim(scope); when(store.claim(any(),any(),anyInt(),anyInt())).thenReturn(claim);
        var page=new SystemAlertLogSource.ErrorPage(List.of(),null,true,false,null);
        when(elk.readErrorPage(any(),any(),any(),any(),any(),any())).thenReturn(page);
        collector(List.of(elk),mapper,store).collect();
        // 回看多久、超时多长来自该范围来源的运行参数。
        verify(store).claim(eq(scope),any(),eq(10),eq(30));
        verify(elk).readErrorPage(eq("workhub-*"),eq(List.of()),eq("TEST"),eq(claim.state().fromTime().toInstant(ZoneOffset.UTC)),eq(claim.state().toTime().toInstant(ZoneOffset.UTC)),isNull());
        verify(store).commit(claim,page); verify(store,never()).fail(any(),any(),anyBoolean());
    }
    @Test void ltsScopeIsReadThroughLtsSourceByLogStreamsAndItsOwnRuntime() {
        var elk=mock(SystemAlertLogSource.class); var lts=mock(SystemAlertLogSource.class);
        var mapper=mock(SystemAlertScopeIngestionMapper.class); var store=mock(SystemAlertCollectionStore.class);
        var scope=scope(); scope.setSourceType("LTS"); prepare(mapper,scope);
        when(mapper.findStreams(any())).thenReturn(List.of(new SystemAlertScopeStreamEntity(1L,1L,"group-1","stream-1",0)));
        enable(elk,"ELK",true,10,30); enable(lts,"LTS",true,7,20);
        var claim=claim(scope); when(store.claim(any(),any(),anyInt(),anyInt())).thenReturn(claim);
        var page=new SystemAlertLogSource.ErrorPage(List.of(),null,true,false,null);
        when(lts.readErrorPage(any(),any(),any(),any(),any(),any())).thenReturn(page);
        collector(List.of(elk,lts),mapper,store).collect();
        // 索引模式仍挂在范围上（改回 ELK 时还在），但 LTS 来源只按日志流读。
        verify(lts).readErrorPage(eq("group-1/stream-1"),eq(List.of()),eq("TEST"),eq(claim.state().fromTime().toInstant(ZoneOffset.UTC)),eq(claim.state().toTime().toInstant(ZoneOffset.UTC)),isNull());
        verify(store).claim(eq(scope),any(),eq(7),eq(20)); verify(store).commit(claim,page);
        verify(elk,never()).runtime(any()); verify(elk,never()).readErrorPage(any(),any(),any(),any(),any(),any());
    }
    @Test void sourceNotInstalledIsRecordedAsScopeFailureInsteadOfFallingBackToElk() {
        var elk=mock(SystemAlertLogSource.class); var mapper=mock(SystemAlertScopeIngestionMapper.class); var store=mock(SystemAlertCollectionStore.class);
        var scope=scope(); scope.setSourceType("LTS"); prepare(mapper,scope); enable(elk,"ELK",true,10,30);
        collector(List.of(elk),mapper,store).collect();
        verify(store,never()).claim(any(),any(),anyInt(),anyInt()); verify(elk,never()).readErrorPage(any(),any(),any(),any(),any(),any());
        verify(mapper).saveFailure(eq(1L),contains("日志来源未安装"));
    }
    @Test void secretLikePairsInFailureMessagesAreMaskedBeforeReachingState() {
        var lts=mock(SystemAlertLogSource.class); var mapper=mock(SystemAlertScopeIngestionMapper.class); var store=mock(SystemAlertCollectionStore.class);
        var scope=scope(); scope.setSourceType("LTS"); prepare(mapper,scope); when(lts.sourceType()).thenReturn("LTS");
        when(lts.runtime(any())).thenThrow(new IllegalStateException("LTS认证失败 ak=AKVALUE sk=SKVALUE task=risk 保持原样"));
        collector(List.of(lts),mapper,store).collect();
        var saved=org.mockito.ArgumentCaptor.forClass(String.class); verify(mapper).saveFailure(eq(1L),saved.capture());
        assertFalse(saved.getValue().contains("AKVALUE")); assertFalse(saved.getValue().contains("SKVALUE"));
        assertTrue(saved.getValue().contains("ak=*** sk=***"), saved.getValue()); assertTrue(saved.getValue().contains("task=risk 保持原样"), saved.getValue());
    }
    @Test void resumesFromReadDownToWhenTheNewAttemptHasNoCursor() {
        var elk=mock(SystemAlertLogSource.class); var mapper=mock(SystemAlertScopeIngestionMapper.class); var store=mock(SystemAlertCollectionStore.class);
        var scope=scope(); prepare(mapper,scope); enable(elk,"ELK",true,10,30); var at=LocalDateTime.of(2026,11,4,8,0);
        var resumed=new SystemAlertCollectionState(1L,"window-2","{}","a".repeat(64),at.minusMinutes(5),at,null,at.minusSeconds(20),null,"ACTIVE","owner",at.plusMinutes(3),0,0,2,at,0,null,at.minusMinutes(3));
        var claim=new SystemAlertCollectionStore.Claim(resumed,new SystemAlertCollectionStore.Definition(scope,List.of()));
        when(store.claim(any(),any(),anyInt(),anyInt())).thenReturn(claim);
        when(elk.readErrorPage(any(),any(),any(),any(),any(),any())).thenReturn(new SystemAlertLogSource.ErrorPage(List.of(),null,true,false,null));
        collector(List.of(elk),mapper,store).collect();
        // REQ-20763a6c：重开后没有游标，时间上界是续读位置而不是窗口终点。
        verify(elk).readErrorPage(eq("workhub-*"),eq(List.of()),eq("TEST"),eq(at.minusMinutes(5).toInstant(ZoneOffset.UTC)),eq(at.minusMinutes(3).toInstant(ZoneOffset.UTC)),isNull());
        verify(store).commit(eq(claim),any());
    }
    @Test void expiredPitRestartsSameClaimInsteadOfCallingLegacyReader() {
        var elk=mock(SystemAlertLogSource.class); var mapper=mock(SystemAlertScopeIngestionMapper.class); var store=mock(SystemAlertCollectionStore.class);
        var scope=scope(); prepare(mapper,scope); enable(elk,"ELK",true,10,30); var claim=claim(scope); when(store.claim(any(),any(),anyInt(),anyInt())).thenReturn(claim);
        when(elk.readErrorPage(any(),any(),any(),any(),any(),any())).thenThrow(new SystemAlertLogSource.RestartRequired("expired"));
        collector(List.of(elk),mapper,store).collect(); verify(store).fail(claim,"expired",true);
        verify(elk,never()).readErrors(any(),any(),any(),any(),any()); verify(store,never()).commit(any(),any());
    }
    @Test void transientErrorKeepsPositionAndNextScopeStillRuns() {
        var elk=mock(SystemAlertLogSource.class); var mapper=mock(SystemAlertScopeIngestionMapper.class); var store=mock(SystemAlertCollectionStore.class);
        var scope=scope(); prepare(mapper,scope); enable(elk,"ELK",true,10,30); var claim=claim(scope); when(store.claim(any(),any(),anyInt(),anyInt())).thenReturn(claim);
        when(elk.readErrorPage(any(),any(),any(),any(),any(),any())).thenThrow(new IllegalStateException("temporarily unavailable"));
        collector(List.of(elk),mapper,store).collect(); verify(store).fail(claim,"temporarily unavailable",false);
    }
    @Test void continuationOnlyReadsPendingEnabledScopesAndDoesNotStartCompletedOnes() {
        var elk=mock(SystemAlertLogSource.class); var mapper=mock(SystemAlertScopeIngestionMapper.class); var store=mock(SystemAlertCollectionStore.class);
        var scope=scope(); prepare(mapper,scope); when(store.pending()).thenReturn(List.of(99L)); enable(elk,"ELK",true,10,30);
        collector(List.of(elk),mapper,store).resume(); verify(store,never()).claim(any(),any(),anyInt(),anyInt());
        verify(elk,never()).runtime(any()); verify(elk,never()).readErrorPage(any(),any(),any(),any(),any(),any());
    }
    private void enable(SystemAlertLogSource source,String type,boolean enabled,int lookback,int timeout) {
        when(source.sourceType()).thenReturn(type);
        when(source.runtime(any())).thenReturn(new SystemAlertLogSource.Runtime(enabled,lookback,timeout,"a".repeat(64)));
    }
    private void prepare(SystemAlertScopeIngestionMapper mapper,SystemAlertScopeEntity scope) {
        when(mapper.findEnabledScopes()).thenReturn(List.of(scope)); when(mapper.findEnabledRules()).thenReturn(List.of());
        when(mapper.findIndexPatterns(any())).thenReturn(List.of(new SystemAlertScopeIndexEntity(1L,1L,"workhub-*",0)));
        when(mapper.findServices(any())).thenReturn(List.of());
        when(mapper.findStreams(any())).thenReturn(List.of());
    }
    private ElkSystemAlertCollector collector(List<SystemAlertLogSource> sources,SystemAlertScopeIngestionMapper mapper,SystemAlertCollectionStore store) {
        return new ElkSystemAlertCollector(new LogSourceRouter(sources),mapper,store);
    }
    private SystemAlertScopeEntity scope() {
        var scope=new SystemAlertScopeEntity();scope.setId(1L);scope.setEnabled(true);scope.setBusinessLineCode("BL000012");scope.setEnvironmentCode("TEST");scope.setWatchMode("ALL");
        scope.setIndexPatterns(List.of("workhub-*"));scope.setIndexPatternExpression("workhub-*");return scope;
    }
    private SystemAlertCollectionStore.Claim claim(SystemAlertScopeEntity scope) {
        var at=LocalDateTime.of(2026,11,4,8,0);
        return new SystemAlertCollectionStore.Claim(new SystemAlertCollectionState(1L,"window","{}","a".repeat(64),at.minusMinutes(5),at,null,null,null,"ACTIVE","owner",at.plusMinutes(3),0,0,1,at,0,null,null),new SystemAlertCollectionStore.Definition(scope,List.of()));
    }
}
