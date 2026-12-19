package cn.aslight.workhub;

import org.junit.jupiter.api.Test;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.core.type.AnnotationMetadata;
import org.springframework.core.type.classreading.CachingMetadataReaderFactory;
import org.springframework.core.type.classreading.MetadataReaderFactory;
import org.springframework.stereotype.Component;

import java.lang.reflect.Constructor;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Spring Bean 的构造函数选择（REQ-8537152e 联调时发现）：类里有多个构造函数（常见的是正式构造之外，为了单测另留一个
 * 带时钟的构造）而没有标 {@code @Autowired} 时，容器会去找无参构造，找不到就报 “No default constructor found”，
 * 应用起不来。各模块的单元测试都是手工 new 服务，发现不了这种问题，所以在这里按类路径扫一遍全部 Bean。
 */
class BeanConstructorWiringTest {
    private static final String AUTOWIRED = "org.springframework.beans.factory.annotation.Autowired";

    @Test
    void springBeansWithSeveralConstructorsSayWhichOneTheContainerShouldUse() throws Exception {
        List<String> problems = new ArrayList<>();
        Set<Class<?>> beans = beanTypes();
        for (Class<?> type : beans) {
            Constructor<?>[] constructors = type.getDeclaredConstructors();
            if (constructors.length < 2) continue;
            // 有公开的无参构造时容器会用它，与现状一致；否则必须恰有一个构造函数标了注入
            boolean publicNoArg = Arrays.stream(constructors)
                    .anyMatch(constructor -> constructor.getParameterCount() == 0 && Modifier.isPublic(constructor.getModifiers()));
            long marked = Arrays.stream(constructors).filter(BeanConstructorWiringTest::isInjectionPoint).count();
            if (marked > 1) problems.add(type.getName() + "（多个构造函数都标了注入）");
            else if (marked == 0 && !publicNoArg) problems.add(type.getName());
        }
        assertTrue(beans.size() > 50, "按类路径应能扫到全部 Spring Bean，实际只有 " + beans.size() + " 个");
        assertTrue(problems.isEmpty(), "有多个构造函数的 Spring Bean 必须恰有一个标 @Autowired，否则容器找不到可用的构造函数：" + problems);
    }

    private static boolean isInjectionPoint(Constructor<?> constructor) {
        return Arrays.stream(constructor.getAnnotations())
                .anyMatch(annotation -> annotation.annotationType().getName().equals(AUTOWIRED)
                        || annotation.annotationType().getName().endsWith(".Inject"));
    }

    /** 类路径上 cn.aslight.workhub 包里带原型注解的顶层类；各模块的 target/classes 与 jar 都算，按类名去重。 */
    private static Set<Class<?>> beanTypes() throws Exception {
        PathMatchingResourcePatternResolver resolver = new PathMatchingResourcePatternResolver();
        MetadataReaderFactory readers = new CachingMetadataReaderFactory(resolver);
        Set<Class<?>> types = new TreeSet<>(Comparator.comparing(Class::getName));
        for (Resource resource : resolver.getResources("classpath*:cn/aslight/workhub/**/*.class")) {
            AnnotationMetadata metadata = readers.getMetadataReader(resource).getAnnotationMetadata();
            String name = metadata.getClassName();
            if (name.contains("$") || metadata.isInterface() || metadata.isAbstract()) continue;
            if (!metadata.hasMetaAnnotation(Component.class.getName())) continue;
            types.add(Class.forName(name, false, BeanConstructorWiringTest.class.getClassLoader()));
        }
        return types;
    }
}
