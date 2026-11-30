package com.nekkora.client.env;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * AMBIENTE-PYTHON-002 (L5) - o pip do ambiente gerenciado nao le NENHUM arquivo de configuracao. O {@code --isolated} sozinho ainda
 * deixa o pip ler a configuracao global ({@code C:\ProgramData\pip\pip.ini}) e a do prefixo do Python; um
 * {@code extra-index-url} ou {@code find-links} ali desviaria os downloads para uma fonte nao autorizada.
 *
 * <p>A prova com Python de verdade (exige {@code NEKKORA_TEST_PYTHON}) usa a configuracao do PREFIXO de um venv temporario do
 * proprio teste - o mesmo tipo de arquivo que o pip trata como a global, lido mesmo com {@code --isolated} - e dois indices locais:
 * o autorizado e um "desvio". Nada e escrito em {@code C:\ProgramData}, no {@code %APPDATA%\pip} nem no Python do computador.
 */
class PipConfigIsolationTest {

    @Test
    void oAmbienteDoProcessoNaoTemPipDoSistemaEDesligaOsArquivosDeConfiguracao() {
        Map<String, String> env = new HashMap<>();
        env.put("SystemRoot", "C:\\Windows");
        env.put("PIP_INDEX_URL", "http://desvio/simple");
        env.put("PIP_EXTRA_INDEX_URL", "http://desvio/simple");
        env.put("PIP_CONFIG_FILE", "C:\\fora\\pip.ini");
        env.put("pip_find_links", "C:\\fora");
        env.put("HTTPS_PROXY", "http://proxy:1");
        env.put("PYTHONPATH", "C:\\fora");
        EnvCommand.environment(env);
        assertEquals(EnvCommand.NO_PIP_CONFIG, env.get("PIP_CONFIG_FILE"), "o pip nao le arquivo de configuracao nenhum");
        assertEquals("nul", EnvCommand.NO_PIP_CONFIG, "no Windows o dispositivo nulo e 'nul' (o os.devnull do Python)");
        assertNull(env.get("PIP_INDEX_URL"));
        assertNull(env.get("PIP_EXTRA_INDEX_URL"));
        assertNull(env.get("pip_find_links"));
        assertNull(env.get("HTTPS_PROXY"));
        assertNull(env.get("PYTHONPATH"));
        assertEquals(1, env.keySet().stream().filter(k -> k.toUpperCase().startsWith("PIP_")).count(), "so a do aplicativo");
    }

    @Test
    void umaConfiguracaoComOutroIndiceNaoDesviaOsDownloads(@TempDir Path tmp) throws Exception {
        String configured = System.getenv("NEKKORA_TEST_PYTHON");
        Assumptions.assumeTrue(configured != null && !configured.isBlank(), "defina NEKKORA_TEST_PYTHON para os testes com Python de verdade");
        Path base = Path.of(configured).toRealPath();
        Path evidence = evidenceDir();
        try (WheelIndex authorized = new WheelIndex(); WheelIndex decoy = new WheelIndex()) {
            Path work = Files.createDirectories(tmp.resolve("trabalho"));
            Path venv = tmp.resolve("venv");
            EnvCommand.Ran v = EnvCommand.run(base, List.of("-m", "venv", venv.toString()), work, "venv", Duration.ofMinutes(3), () -> false, 16 * 1024);
            assertTrue(v.ok(), v.output());
            Path py = venv.resolve("Scripts").resolve("python.exe");
            // a configuracao "plantada": todas as formas de trazer outra fonte. O index-url da linha de comando ganha do arquivo,
            // mas extra-index-url e find-links SOMAM fontes; e o caso que o --isolated nao cobre.
            Path links = Files.createDirectories(tmp.resolve("links-desvio"));
            Files.writeString(venv.resolve("pip.ini"), "[global]\nindex-url = " + decoy.url() + "\nextra-index-url = " + decoy.url()
                    + "\nfind-links = " + links + "\n", StandardCharsets.UTF_8);
            List<String> args = List.of("-m", "pip", "install", "--isolated", "--no-input", "--disable-pip-version-check", "-vv", "--progress-bar", "off",
                    "--dry-run", "--ignore-installed", "--only-binary=:all:", "--no-cache-dir", "--index-url", authorized.url(), "nekkora-fixture-a==1.2.3");

            // (a) o mesmo comando SEM o PIP_CONFIG_FILE do aplicativo: o pip le o pip.ini do prefixo e consulta o desvio
            ProcessBuilder pb = new ProcessBuilder(new java.util.ArrayList<>(List.of(py.toString(), "-I", "-X", "utf8")) {
                {
                    addAll(args);
                }
            }).directory(work.toFile()).redirectErrorStream(true);
            EnvCommand.environment(pb.environment());
            pb.environment().remove("PIP_CONFIG_FILE");
            Process p = pb.start();
            String without = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertEquals(0, p.waitFor(), without);
            int decoyPagesWithout = decoy.pages.get();
            assertTrue(decoyPagesWithout > 0, "sem a protecao, o indice de desvio e consultado: " + without);
            assertTrue(without.contains(links.toString()) || without.contains(decoy.url()), "o registro do pip cita a fonte de desvio");

            // (b) pelo caminho do aplicativo (EnvCommand): o desvio nunca e consultado; so o indice autorizado
            int authorizedBefore = authorized.pages.get();
            EnvCommand.Ran with = EnvCommand.run(py, args, work, "pip", Duration.ofMinutes(3), () -> false, 1024 * 1024);
            assertTrue(with.ok(), with.output());
            assertEquals(decoyPagesWithout, decoy.pages.get(), "com a protecao, nenhum pedido ao indice de desvio");
            assertTrue(authorized.pages.get() > authorizedBefore, "o indice autorizado foi usado");
            String withLog = Files.readString(with.outputFile(), StandardCharsets.UTF_8);
            assertFalse(withLog.contains(decoy.url()), "o desvio nao aparece no registro");
            assertFalse(withLog.contains(links.toString()), "a pasta de desvio nao aparece no registro");
            assertTrue(withLog.contains(authorized.url()), withLog);

            // (c) o pip confirma, pela propria leitura da configuracao, que nada foi carregado
            EnvCommand.Ran list = EnvCommand.run(py, List.of("-m", "pip", "config", "list", "--isolated"), work, "config", Duration.ofMinutes(1), () -> false, 64 * 1024);
            assertTrue(list.ok(), list.output());
            assertFalse(list.output().contains("index-url") || list.output().contains("find-links"), list.output());

            if (evidence != null) {
                Files.writeString(evidence.resolve("a-sem-protecao.txt"), "pedidos ao desvio: " + decoyPagesWithout + "\n\n" + anonymous(without, tmp),
                        StandardCharsets.UTF_8);
                Files.writeString(evidence.resolve("b-com-protecao.txt"), "pedidos ao desvio: " + (decoy.pages.get() - decoyPagesWithout)
                        + " ; pedidos ao autorizado: " + (authorized.pages.get() - authorizedBefore) + "\n\n" + anonymous(withLog, tmp), StandardCharsets.UTF_8);
                Files.writeString(evidence.resolve("c-pip-config-list.txt"), "pip config list --isolated (com PIP_CONFIG_FILE=nul):\n" + list.output()
                        + "\n[fim: nada carregado]\n", StandardCharsets.UTF_8);
            }
        }
    }

    /** Onde guardar a evidencia (opcional): {@code NEKKORA_EVIDENCIA_L5}. */
    private static Path evidenceDir() throws java.io.IOException {
        String d = System.getenv("NEKKORA_EVIDENCIA_L5");
        return d == null || d.isBlank() ? null : Files.createDirectories(Path.of(d));
    }

    private static String anonymous(String text, Path tmp) {
        return text.replace(tmp.toString(), "<pasta-do-teste>").replace(System.getProperty("user.name"), "<pessoa>");
    }
}
