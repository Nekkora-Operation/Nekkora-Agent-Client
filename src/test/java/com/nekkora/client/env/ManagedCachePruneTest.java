package com.nekkora.client.env;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * AMBIENTE-PYTHON-002 (L8) - a poda do cache pelo limite, controlada e sem Python nem rede: um cache com a forma do do pip 25
 * ({@code http-v2} com as respostas guardadas e {@code wheels} com os wheels montados), arquivos de tamanhos realistas e datas
 * diferentes, e o que NAO e do cache em volta (tentativas, resultados e o outro lado de uma juncao). O teste com Python de verdade
 * ({@code ManagedEnvironmentsTest}) ja prova que a poda nao roda durante um preparo.
 */
class ManagedCachePruneTest {

    @Test
    void aPodaDoCacheComAFormaDoDoPipTiraOsMaisAntigosAteAbaixoDe80PorCentoESoDentroDoCache(@TempDir Path tmp) throws Exception {
        Path remota = Files.createDirectories(tmp.resolve("remota"));
        AtomicInteger limit = new AtomicInteger(1); // 1 MiB: alvo da poda = 80% = 838.860 bytes
        ManagedEnvironments envs = new ManagedEnvironments(remota, ManagedEnvironments.PYPI, limit::get);
        Path cache = Files.createDirectories(envs.cacheDir());
        Instant now = Instant.now();

        // o cache: respostas HTTP (corpo e cabecalho) e wheels montados, com idades misturadas entre as duas arvores
        Map<Path, Integer> ages = new LinkedHashMap<>();
        ages.put(file(cache.resolve("http-v2/a/1/9/f/c/a19fc0e1b2.body"), 240 * 1024), 900);
        ages.put(file(cache.resolve("http-v2/a/1/9/f/c/a19fc0e1b2"), 2 * 1024), 899);
        ages.put(file(cache.resolve("wheels/3e/7a/91/certifi-2024.8.30-py3-none-any.whl"), 160 * 1024), 800);
        ages.put(file(cache.resolve("http-v2/0/4/c/2/d/04c2d9.body"), 300 * 1024), 700);
        ages.put(file(cache.resolve("http-v2/0/4/c/2/d/04c2d9"), 2 * 1024), 699);
        ages.put(file(cache.resolve("wheels/11/aa/0f/idna-3.10-py3-none-any.whl"), 70 * 1024), 500);
        ages.put(file(cache.resolve("http-v2/f/f/0/0/1/ff001.body"), 230 * 1024), 300);
        ages.put(file(cache.resolve("http-v2/f/f/0/0/1/ff001"), 2 * 1024), 299);
        ages.put(file(cache.resolve("wheels/5b/c4/de/six-1.17.0-py2.py3-none-any.whl"), 11 * 1024), 100);
        ages.put(file(cache.resolve("http-v2/9/9/9/9/9/99999.body"), 200 * 1024), 10);
        ages.forEach((f, age) -> touch(f, now.minusSeconds(age)));

        // o que NAO e do cache, mais antigo que tudo: nunca entra na conta nem sai
        Path result = file(remota.resolve("tentativas/0f5c/saidas/resultado.json"), 300 * 1024);
        touch(result, now.minusSeconds(100_000));
        Path venv = file(remota.resolve("tentativas/0f5c/ambiente/Lib/site-packages/six.py"), 40 * 1024);
        touch(venv, now.minusSeconds(100_000));
        Path outside = file(tmp.resolve("pessoal/instalacao-pessoal.whl"), 500 * 1024);
        touch(outside, now.minusSeconds(100_000));
        Path junction = cache.resolve("wheels/juncao");
        Process p = new ProcessBuilder("cmd", "/c", "mklink", "/J", junction.toString(), outside.getParent().toString()).redirectErrorStream(true).start();
        p.getInputStream().readAllBytes();
        boolean withJunction = p.waitFor() == 0 && Files.exists(junction.resolve("instalacao-pessoal.whl"));
        try {
            check(envs, cache, ages, result, venv, outside, junction, withJunction, limit);
        } finally {
            // a pasta temporaria do JUnit nao sabe apagar juncao: sai pela remocao segura do aplicativo (que nao a segue)
            com.nekkora.client.run.SafeTree.delete(remota);
        }
        assertTrue(Files.exists(outside), "a remocao da pasta tambem nao seguiu a juncao");
        Assumptions.assumeTrue(withJunction, "juncao nao pode ser criada aqui (o resto do teste passou)");
    }

    private static void check(ManagedEnvironments envs, Path cache, Map<Path, Integer> ages, Path result, Path venv, Path outside, Path junction,
                              boolean withJunction, AtomicInteger limit) throws Exception {

        long before = envs.cacheBytes();
        assertEquals(ages.keySet().stream().mapToLong(ManagedCachePruneTest::size).sum(), before, "o tamanho do cache so conta o que e do cache");
        assertTrue(before > 0.8 * 1024 * 1024, "o cache comeca acima do alvo: " + before);

        int removed = envs.pruneCache();

        long after = envs.cacheBytes();
        assertTrue(after < 0.8 * 1024 * 1024, "abaixo de 80% do limite: " + after);
        List<Path> gone = new ArrayList<>();
        List<Path> kept = new ArrayList<>();
        ages.keySet().forEach(f -> (Files.exists(f) ? kept : gone).add(f));
        assertEquals(gone.size(), removed);
        assertTrue(removed > 0 && !kept.isEmpty(), "sai uma parte, nao tudo");
        int oldestKept = kept.stream().mapToInt(ages::get).max().orElseThrow();
        int newestGone = gone.stream().mapToInt(ages::get).min().orElseThrow();
        assertTrue(newestGone > oldestKept, "os mais antigos saem primeiro (saiu ate " + newestGone + " s, ficou desde " + oldestKept + " s)");
        // e para logo que fica abaixo do alvo: devolver o mais novo dos que sairam passaria do alvo
        Path lastGone = gone.stream().min((a, b) -> Integer.compare(ages.get(a), ages.get(b))).orElseThrow();
        assertTrue(after + size(lastGone) >= 0.8 * 1024 * 1024, "nada alem do necessario saiu");

        assertTrue(Files.exists(result) && Files.size(result) == 300 * 1024, "resultado aguardando entrega fica");
        assertTrue(Files.exists(venv), "arquivos de uma tentativa ficam");
        assertTrue(Files.exists(outside) && Files.size(outside) == 500 * 1024, "instalacao pessoal fora do cache fica");
        if (withJunction) {
            assertTrue(Files.exists(junction.resolve("instalacao-pessoal.whl")), "a juncao nao e seguida: o outro lado fica intacto");
        }

        // segunda poda: ja abaixo do alvo, nada sai
        assertEquals(0, envs.pruneCache());
        // limite maior (a pessoa aumentou): nada sai
        limit.set(2048);
        file(cache.resolve("wheels/77/00/aa/novo-1.0-py3-none-any.whl"), 600 * 1024);
        assertEquals(0, envs.pruneCache());
    }

    private static final Map<Path, Long> sizes = new java.util.concurrent.ConcurrentHashMap<>();

    private static long size(Path f) {
        return sizes.get(f);
    }

    private static Path file(Path f, int bytes) throws Exception {
        Files.createDirectories(f.getParent());
        Files.write(f, new byte[bytes]);
        sizes.put(f, (long) bytes);
        return f;
    }

    private static void touch(Path f, Instant at) {
        try {
            Files.setLastModifiedTime(f, FileTime.from(at));
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
