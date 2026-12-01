package com.exifcopy.mobile;

import java.util.ArrayList;
import java.util.List;

final class BatchPlan {
    record Pair<T>(T source, T target) {}

    static <T> List<Pair<T>> oneToMany(List<T> sources, List<T> targets) {
        List<Pair<T>> pairs = new ArrayList<>();
        if (sources.size() == 1) {
            for (T target : targets) pairs.add(new Pair<>(sources.get(0), target));
        }
        return pairs;
    }

    static <T> List<Pair<T>> byRow(List<T> sources, List<T> targets) {
        if (sources.isEmpty() || sources.size() != targets.size()) return List.of();
        List<Pair<T>> pairs = new ArrayList<>(sources.size());
        for (int i = 0; i < sources.size(); i++) pairs.add(new Pair<>(sources.get(i), targets.get(i)));
        return pairs;
    }

    static String base(String fileName) {
        int dot = fileName.lastIndexOf('.');
        return dot > 0 ? fileName.substring(0, dot) : fileName;
    }
}
