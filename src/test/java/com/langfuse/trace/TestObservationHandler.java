package com.langfuse.trace;

import io.micrometer.common.KeyValue;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationHandler;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 测试用 observation 收集器：在 onStart 记录 context（同一对象，收尾写入的属性随后可见），
 * 供断言 span 名 / contextualName / 高基数属性。
 */
final class TestObservationHandler implements ObservationHandler<Observation.Context> {

    private final List<Observation.Context> captured = new CopyOnWriteArrayList<>();

    @Override
    public boolean supportsContext(Observation.Context context) {
        return true;
    }

    @Override
    public void onStart(Observation.Context context) {
        captured.add(context);
    }

    List<Observation.Context> contexts() {
        return captured;
    }

    /** 按 observation 名（{@code Observation.createNotStarted} 的第一个参数）取唯一 context */
    Observation.Context single(String name) {
        List<Observation.Context> matched = captured.stream()
                .filter(context -> name.equals(context.getName()))
                .toList();
        assertThat(matched).as("name=%s 的 observation 数量", name).hasSize(1);
        return matched.get(0);
    }

    /** 读取高基数属性值；不存在返回 null */
    static String hca(Observation.Context context, String key) {
        for (KeyValue kv : context.getHighCardinalityKeyValues()) {
            if (key.equals(kv.getKey())) {
                return kv.getValue();
            }
        }
        return null;
    }
}
