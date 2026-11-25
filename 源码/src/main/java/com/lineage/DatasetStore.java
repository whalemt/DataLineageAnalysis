package com.lineage;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 内存数据集仓库（LRU，最多保留 8 个，示例数据集常驻）。 */
public final class DatasetStore {

    private static final int MAX = 8;
    private static final Map<String, Model.Dataset> DATA = new LinkedHashMap<String, Model.Dataset>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Model.Dataset> eldest) {
            if (size() <= MAX) return false;
            if ("demo".equals(eldest.getKey())) return false;
            return true;
        }
    };

    private DatasetStore() {
    }

    public static synchronized Model.Dataset put(Model.Dataset ds) {
        DATA.put(ds.id, ds);
        return ds;
    }

    public static synchronized Model.Dataset get(String id) {
        if (id == null) return null;
        return DATA.get(id);
    }

    public static synchronized List<Model.Dataset> list() {
        return new ArrayList<>(DATA.values());
    }

    public static synchronized void remove(String id) {
        if (id != null && !"demo".equals(id)) DATA.remove(id);
    }
}
