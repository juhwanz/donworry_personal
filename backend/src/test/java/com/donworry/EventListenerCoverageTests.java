package com.donworry;

import static org.assertj.core.api.Assertions.assertThat;

import com.tngtech.archunit.core.importer.ClassFileImporter;
import java.lang.reflect.Method;
import java.util.HashSet;
import java.util.Set;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.junit.platform.commons.annotation.Testable;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.modulith.events.ApplicationModuleListener;
import org.springframework.transaction.event.TransactionalEventListener;

class EventListenerCoverageTests {

    // 트랜잭션 이벤트 수신 메서드마다 활성 중복 수신 테스트가 등록돼 있어야 한다
    @Test
    void eventListeners_haveDuplicateDeliveryTests() throws NoSuchMethodException {
        Set<Method> listeners = new HashSet<>();
        Set<Method> covered = new HashSet<>();
        for (var type : new ClassFileImporter().importPackages("com.donworry")) {
            for (var method : type.getMethods()) {
                if (method.isAnnotatedWith(ApplicationModuleListener.class)
                        || method.isAnnotatedWith(TransactionalEventListener.class)
                        || method.isMetaAnnotatedWith(TransactionalEventListener.class)) {
                    var declared = method.reflect();
                    if (declared.getDeclaringClass()
                            .getProtectionDomain()
                            .getCodeSource()
                            .getLocation()
                            .equals(DonWorryApplication.class
                                    .getProtectionDomain()
                                    .getCodeSource()
                                    .getLocation())) {
                        listeners.add(declared);
                    }
                }
                if (method.isAnnotatedWith(DuplicateDeliveryTest.class)) {
                    var test = method.reflect();
                    var coverage = test.getAnnotation(DuplicateDeliveryTest.class);
                    assertThat(AnnotatedElementUtils.hasAnnotation(test, Testable.class))
                            .as("%s는 JUnit 테스트여야 한다", test)
                            .isTrue();
                    assertThat(test.isAnnotationPresent(Disabled.class)
                                    || test.getDeclaringClass().isAnnotationPresent(Disabled.class))
                            .as("%s는 비활성화할 수 없다", test)
                            .isFalse();
                    covered.add(coverage.listener().getDeclaredMethod(coverage.method(), coverage.event()));
                }
            }
        }

        assertThat(listeners).isNotEmpty().containsExactlyInAnyOrderElementsOf(covered);
    }
}
