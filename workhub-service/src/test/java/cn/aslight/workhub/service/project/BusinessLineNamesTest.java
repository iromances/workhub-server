package cn.aslight.workhub.service.project;

import cn.aslight.workhub.dao.project.BusinessLineMapper;
import cn.aslight.workhub.model.project.BusinessLineEntity;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 编码到名称的解析与缓存（REQ-a4dda753，Design §2）。 */
class BusinessLineNamesTest {

    private static final long START = Instant.parse("2026-12-21T08:00:00Z").toEpochMilli();

    @Test
    void resolvesTheNameAndWritesTheLabel() {
        BusinessLineNames names = new BusinessLineNames(mapper(lines()), clock(START));
        assertEquals("保费分期", names.nameOf("BL000001"));
        assertEquals("保费分期（BL000001）", names.label("BL000001"));
        assertEquals("BL000014", names.label("BL000014"), "名称为空的业务线只写编码");
        assertEquals("全部业务线", names.label("*"));
        assertNull(names.nameOf("BL000012"), "不在主数据里的编码没有名称");
        assertEquals("BL000012", names.label("BL000012"), "历史编码退回编码本身");
        assertNull(names.nameOf(" "), "空编码不查");
    }

    @Test
    void readsTheMasterDataOnceWithinTheTtlAndAgainAfterIt() {
        BusinessLineMapper mapper = mapper(lines());
        MutableClock clock = new MutableClock(START);
        BusinessLineNames names = new BusinessLineNames(mapper, clock);

        names.label("BL000001");
        names.label("BL000002");
        names.label("BL000002");
        verify(mapper, times(1)).findAll(null);

        clock.advanceMillis(BusinessLineNames.TTL.toMillis() - 1);
        names.label("BL000001");
        verify(mapper, times(1)).findAll(null);

        when(mapper.findAll(null)).thenReturn(List.of(line("BL000001", "保费分期（新）")));
        clock.advanceMillis(1);
        assertEquals("保费分期（新）（BL000001）", names.label("BL000001"), "到期后重查，改名、停用与删除最迟一个周期后生效");
        verify(mapper, times(2)).findAll(null);
    }

    @Test
    void keepsThePreviousNamesAndRetriesLaterWhenTheQueryFails() {
        BusinessLineMapper mapper = mapper(lines());
        MutableClock clock = new MutableClock(START);
        BusinessLineNames names = new BusinessLineNames(mapper, clock);
        assertEquals("保费分期（BL000001）", names.label("BL000001"));

        when(mapper.findAll(null)).thenThrow(new IllegalStateException("db down"));
        clock.advanceMillis(BusinessLineNames.TTL.toMillis());
        assertEquals("保费分期（BL000001）", names.label("BL000001"), "刷新失败时沿用上一份对照表");
        assertEquals("BL000003", names.label("BL000003"), "上一份里没有的编码退回编码，不抛异常");
        clock.advanceMillis(BusinessLineNames.RETRY_DELAY.toMillis() - 1);
        names.label("BL000001");
        verify(mapper, times(2)).findAll(null);

        // 上面的桩会抛异常，再用 when(mapper.findAll(null)) 会先触发它；换 doReturn 的写法
        doReturn(List.of(line("BL000001", "账单管理"), line("BL000002", "账单管理"))).when(mapper).findAll(null);
        clock.advanceMillis(1);
        assertEquals("账单管理（BL000001）", names.label("BL000001"), "过了重试间隔后重查");
        assertEquals("账单管理（BL000002）", names.label("BL000002"), "两条业务线同名时各自带编码，仍然分得清");
    }

    @Test
    void aFailingFirstQueryStillOnlyWritesCodes() {
        BusinessLineMapper mapper = mapper(List.of());
        when(mapper.findAll(null)).thenThrow(new IllegalStateException("db down"));
        BusinessLineNames names = new BusinessLineNames(mapper, clock(START));
        assertEquals("BL000001", names.label("BL000001"), "一份对照表都没有过时也不抛异常");
    }

    @Test
    void fixedAndNoneNeverTouchTheDatabase() {
        BusinessLineMapper mapper = mapper(lines());
        assertEquals("保费分期（BL000001）", BusinessLineNames.fixed(Map.of("BL000001", "保费分期")).label("BL000001"));
        assertEquals("BL000002", BusinessLineNames.fixed(Map.of("BL000001", "保费分期")).label("BL000002"));
        BusinessLineNames none = BusinessLineNames.none();
        assertEquals("BL000001", none.label("BL000001"));
        assertEquals("全部业务线", none.label("*"));
        assertNull(none.nameOf("BL000001"));
        verify(mapper, never()).findAll(any());
    }

    private static BusinessLineMapper mapper(List<BusinessLineEntity> lines) {
        BusinessLineMapper mapper = mock(BusinessLineMapper.class);
        when(mapper.findAll(null)).thenReturn(lines);
        return mapper;
    }

    private static List<BusinessLineEntity> lines() {
        return List.of(line("BL000001", "保费分期"), line("BL000002", "账单管理"), line("BL000014", null));
    }

    private static BusinessLineEntity line(String code, String name) {
        BusinessLineEntity entity = new BusinessLineEntity();
        entity.setBusinessLineCode(code);
        entity.setBusinessLineName(name);
        return entity;
    }

    private static Clock clock(long millis) {
        return Clock.fixed(Instant.ofEpochMilli(millis), ZoneOffset.UTC);
    }

    /** 可以拨动的时钟：按毫累加。 */
    private static final class MutableClock extends Clock {
        private final ZoneId zone;
        private long millis;

        private MutableClock(long millis) {
            this(ZoneOffset.UTC, millis);
        }

        private MutableClock(ZoneId zone, long millis) {
            this.zone = zone;
            this.millis = millis;
        }

        private void advanceMillis(long delta) {
            millis += delta;
        }

        @Override
        public ZoneId getZone() {
            return zone;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return new MutableClock(zone, millis);
        }

        @Override
        public Instant instant() {
            return Instant.ofEpochMilli(millis);
        }
    }
}
