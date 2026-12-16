package com.lineage;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 内存数据集仓库（LRU，最多保留 8 个，示例数据集常驻不淘汰）。 */
public final class DatasetStore {

    private static final int MAX = 8;
    private static final Map<String, Model.Dataset> DATA = new LinkedHashMap<String, Model.Dataset>(16, 0.75f, true);

    private DatasetStore() {
    }

    public static synchronized Model.Dataset put(Model.Dataset ds) {
        DATA.put(ds.id, ds);
        evictOverflow();
        return ds;
    }

    /**
     * 超限时从最久未访问开始淘汰，跳过 demo。
     * 注意不能用 removeEldestEntry：最老条目是 demo 时它会放弃淘汰，导致无界增长。
     */
    private static void evictOverflow() {
        while (DATA.size() > MAX) {
            boolean removed = false;
            Iterator<String> it = DATA.keySet().iterator();
            while (it.hasNext()) {
                String id = it.next();
                if (!"demo".equals(id)) {
                    it.remove();
                    removed = true;
                    break;
                }
            }
            if (!removed) break; // 只剩 demo，不再淘汰
        }
    }

    public static synchronized Model.Dataset get(String id) {
        if (id == null) return null;
        return DATA.get(id);
    }

    /** 按创建时间排序返回，避免 access-order 导致列表顺序漂移。 */
    public static synchronized List<Model.Dataset> list() {
        List<Model.Dataset> all = new ArrayList<>(DATA.values());
        Collections.sort(all, new Comparator<Model.Dataset>() {
            @Override
            public int compare(Model.Dataset a, Model.Dataset b) {
                return Long.compare(a.createdAt, b.createdAt);
            }
        });
        return all;
    }

    public static synchronized void remove(String id) {
        if (id != null && !"demo".equals(id)) DATA.remove(id);
    }

    /** 当前保留的数据集数量（测试与监控用）。 */
    public static synchronized int size() {
        return DATA.size();
    }
}
