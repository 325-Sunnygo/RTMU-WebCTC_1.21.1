package org.webctc.graphql;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * 鍵ごとの状態を、最初は全部、その後は変わった分だけ配る (本家 domain/StateStream)。
 * 受け手は epoch と鍵ごとの seq を覚えていて、つなぎ直した時は続きから受け取れる
 */
public final class StateStream<K, V> {
    /** value が null なら、その鍵は無くなった */
    public record Entry<K, V>(K key, long seq, V value) {
    }

    public record Batch<K, V>(String epoch, boolean snapshot, List<Entry<K, V>> entries) {
    }

    /** keys が null なら全部 */
    public record Request<K>(Set<K> keys, String epoch, Map<K, Long> cursors) {
    }

    private static final int HISTORY = 4096;

    private String epoch = UUID.randomUUID().toString();
    /** 消えた鍵も、同じ epoch の間は番号を覚えておく */
    private final Map<K, Entry<K, V>> latest = new LinkedHashMap<>();
    private final ArrayDeque<Entry<K, V>> history = new ArrayDeque<>();
    private final Set<K> seededKeys = new HashSet<>();
    private Set<K> activeKeys = Set.of();
    private final Set<Runnable> subscribers = new HashSet<>();

    /** 全部を入れ替えて、受け手をつなぎ直させる */
    public synchronized void reset(Map<K, V> values) {
        List<Runnable> old = new ArrayList<>(this.subscribers);
        this.epoch = UUID.randomUUID().toString();
        this.history.clear();
        this.latest.clear();
        this.seededKeys.clear();
        this.seededKeys.addAll(values.keySet());
        values.forEach((key, value) -> this.latest.put(key, new Entry<>(key, 0, value)));
        this.activeKeys = new HashSet<>(values.keySet());
        old.forEach(Runnable::run);
    }

    /** 今の全部を渡す。変わった鍵だけ番号が進む */
    public synchronized void publish(Map<K, V> values) {
        boolean changed = false;
        for (Map.Entry<K, V> entry : values.entrySet()) {
            changed |= this.record(entry.getKey(), entry.getValue());
        }
        for (K key : this.activeKeys) {
            if (!values.containsKey(key)) {
                changed |= this.record(key, null);
            }
        }
        this.activeKeys = new HashSet<>(values.keySet());
        if (changed) {
            new ArrayList<>(this.subscribers).forEach(Runnable::run);
        }
    }

    private boolean record(K key, V value) {
        Entry<K, V> previous = this.latest.get(key);
        if (Objects.equals(previous == null ? null : previous.value, value)) {
            return false;
        }
        Entry<K, V> entry = new Entry<>(key, (previous == null ? 0 : previous.seq) + 1, value);
        this.latest.put(key, entry);
        this.history.addLast(entry);
        if (this.history.size() > HISTORY) {
            this.history.removeFirst();
        }
        return true;
    }

    /** 今ある値 */
    public synchronized List<V> values() {
        List<V> out = new ArrayList<>();
        this.latest.values().forEach(entry -> {
            if (entry.value != null) {
                out.add(entry.value);
            }
        });
        return out;
    }

    /** wake: 変わった時に呼ばれる。最初に送る分を返す (無ければ null) */
    public synchronized Batch<K, V> subscribe(Request<K> request, Runnable wake) {
        Batch<K, V> first = this.read(request.keys, request.epoch, request.cursors);
        this.subscribers.add(wake);
        return first;
    }

    public synchronized void unsubscribe(Runnable wake) {
        this.subscribers.remove(wake);
    }

    /** 受け手が持っている所からの続き。続けられなければ全部。送る物が無ければ null */
    public synchronized Batch<K, V> read(Set<K> keys, String previousEpoch, Map<K, Long> cursors) {
        List<Entry<K, V>> current = new ArrayList<>();
        if (keys == null) {
            current.addAll(this.latest.values());
        } else {
            for (K key : keys) {
                Entry<K, V> entry = this.latest.get(key);
                current.add(entry != null ? entry : new Entry<>(key, 0, null));
            }
        }
        if (!this.epoch.equals(previousEpoch) || !this.hasValidBaseline(current, cursors, keys != null)) {
            return new Batch<>(this.epoch, true, current);
        }
        List<Entry<K, V>> pending = current.stream().filter(entry -> entry.seq != cursors.getOrDefault(entry.key, 0L)).toList();
        if (pending.isEmpty()) {
            return null;
        }
        List<Entry<K, V>> replay = this.continuousReplay(keys, cursors, pending);
        return replay == null ? new Batch<>(this.epoch, true, current) : new Batch<>(this.epoch, false, replay);
    }

    private boolean hasValidBaseline(Collection<Entry<K, V>> current, Map<K, Long> cursors, boolean explicit) {
        for (Entry<K, V> entry : current) {
            Long seq = cursors.get(entry.key);
            // 鍵を指定した受け手と、最初から在った鍵は、番号を持っていないと続けられない
            boolean hasBaseline = seq != null || !explicit && !this.seededKeys.contains(entry.key);
            long known = seq == null ? 0 : seq;
            if (!hasBaseline || known < 0 || known > entry.seq) {
                return false;
            }
        }
        return true;
    }

    private List<Entry<K, V>> continuousReplay(Set<K> keys, Map<K, Long> cursors, List<Entry<K, V>> pending) {
        Set<K> awaitingFirst = new HashSet<>();
        pending.forEach(entry -> awaitingFirst.add(entry.key));
        List<Entry<K, V>> replay = new ArrayList<>();
        for (Entry<K, V> entry : this.history) {
            if (keys != null && !keys.contains(entry.key)) {
                continue;
            }
            long seq = cursors.getOrDefault(entry.key, 0L);
            if (entry.seq <= seq) {
                continue;
            }
            // 履歴は新しい側だけ残るので、抜けるのは鍵ごとの最初の 1 つだけ
            if (awaitingFirst.remove(entry.key) && entry.seq != seq + 1) {
                return null;
            }
            replay.add(entry);
        }
        return awaitingFirst.isEmpty() ? replay : null;
    }

    /** 受け手 1 人分の位置。送った分だけ進める */
    public static final class Cursor<K> {
        public final Set<K> keys;
        private String epoch;
        private final Map<K, Long> seqs = new HashMap<>();

        public Cursor(Request<K> request) {
            this.keys = request.keys;
            this.epoch = request.epoch;
            this.seqs.putAll(request.cursors);
        }

        public <V> Batch<K, V> next(StateStream<K, V> stream) {
            return this.sent(stream.read(this.keys, this.epoch, this.seqs));
        }

        public <V> Batch<K, V> sent(Batch<K, V> batch) {
            if (batch != null) {
                if (batch.snapshot) {
                    this.seqs.clear();
                }
                batch.entries.forEach(entry -> this.seqs.put(entry.key, entry.seq));
                this.epoch = batch.epoch;
            }
            return batch;
        }
    }
}
