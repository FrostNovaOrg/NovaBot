package org.frostnova.nova.core.plugin.proxy;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/** 只有收到口令拒绝的账号才有记录。到期仅放行一个探测，避免多个连接池一起重试。 */
final class Socks5AuthenticationCooldown {
    static final Socks5AuthenticationCooldown SHARED = new Socks5AuthenticationCooldown(System::nanoTime);
    private static final Logger log = LoggerFactory.getLogger(Socks5AuthenticationCooldown.class);
    private final LongSupplier nanoTime;
    private final Map<Account, Entry> entries = new HashMap<>();

    record Account(String host, int port, String username) {
        Account(Socks5ProxySettings settings) {
            this(settings.host(), settings.port(), settings.username());
        }
    }

    private static final class Entry {
        int seconds;
        long retryAt;
        CompletableFuture<?> probe;
    }

    Socks5AuthenticationCooldown(LongSupplier nanoTime) {
        this.nanoTime = nanoTime;
    }

    synchronized boolean allow(Account account, CompletableFuture<?> attempt) {
        if (attempt.isDone()) return false;
        var entry = entries.get(account);
        if (entry == null || entry.probe == attempt) return true;
        if (entry.probe != null || nanoTime.getAsLong() - entry.retryAt < 0) return false;
        entry.probe = attempt;
        return true;
    }

    synchronized void rejected(Account account, CompletableFuture<?> attempt) {
        if (attempt.isDone()) return;
        var entry = entries.computeIfAbsent(account, ignored -> new Entry());
        // 同一次冷却前已出发的并发连接，不能把等待时间再翻倍。
        if (entry.seconds != 0 && entry.probe != attempt) return;
        entry.seconds = entry.seconds == 0 ? 30 : Math.min(300, entry.seconds * 2);
        entry.retryAt = nanoTime.getAsLong() + TimeUnit.SECONDS.toNanos(entry.seconds);
        entry.probe = null;
        log.warn("SOCKS5 代理 {}:{} 拒绝了用户名或口令，冷却 {} 秒", account.host(), account.port(), entry.seconds);
    }

    synchronized void authenticated(Account account) {
        entries.remove(account);
    }

    synchronized void finished(Account account, CompletableFuture<?> attempt) {
        var entry = entries.get(account);
        if (entry != null && entry.probe == attempt) entry.probe = null;
    }
}
