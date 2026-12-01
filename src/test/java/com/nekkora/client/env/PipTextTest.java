package com.nekkora.client.env;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.List;

import org.junit.jupiter.api.Test;

/** AMBIENTE-PYTHON-001 - a leitura do que o pip escreveu: a fase da falha e a remocao de segredos do registro. Sem processo. */
class PipTextTest {

    @Test
    void aFaseDaFalhaDaResolucaoVemDoQueOPipDisseComARedeAntesDoNaoAchou() {
        // AMBIENTE-PYTHON-002: "No matching distribution" SEM a evidencia do -vv nao vira mais "sem wheel compativel": e a causa
        // nao determinada, dita assim
        PipText.Classified semEvidencia = PipText.resolution(null,
                "ERROR: Could not find a version that satisfies the requirement pandas==2.2.3 (from versions: none)\n"
                        + "ERROR: No matching distribution found for pandas==2.2.3\n");
        assertEquals("OTHER", semEvidencia.phase());
        assertEquals("pandas==2.2.3", semEvidencia.requirement());
        assertTrue(semEvidencia.detail().contains("Não foi possível determinar"), semEvidencia.detail());
        assertEquals("NOT_FOUND", PipText.resolution(null, "Could not fetch URL https://pypi.org/simple/x/: 404 Client Error: Not Found for url - skipping\n"
                + "ERROR: No matching distribution found for x==1\n").phase());
        // sem rede o pip TAMBEM diz "No matching distribution": a rede decide primeiro
        assertEquals("INDEX_UNREACHABLE", PipText.resolution(null, "WARNING: Retrying (Retry(total=4)) after connection broken by "
                + "'NewConnectionError(...: Failed to establish a new connection: [WinError 10061]')': /simple/x/\n"
                + "ERROR: No matching distribution found for x==1\n").phase());
        assertEquals("RESOLUTION_CONFLICT", PipText.resolution(null, "ERROR: Cannot install a==1 and b==2 because these package versions have conflicting "
                + "dependencies.\nERROR: ResolutionImpossible: for help visit ...\n").phase());
        assertEquals("OTHER", PipText.resolution(null, "ERROR: algo inesperado\n").phase());
    }

    /** Uma saida REAL do pip 25.0.1 com {@code -vv} (pip-vv/*.txt; caminhos locais trocados), lida como arquivo, como no aplicativo. */
    private static PipText.Classified real(String file) throws Exception {
        java.net.URL u = PipTextTest.class.getResource("pip-vv/" + file);
        assertNotNull(u, file);
        java.nio.file.Path p = java.nio.file.Path.of(u.toURI());
        return PipText.resolution(p, "");
    }

    @Test
    void comAEvidenciaDoPipVvProjetoEVersaoInexistentesSaoDistinguidosDeArquivoIncompativel() throws Exception {
        // indice local (127.0.0.1), pip 25.0.1, --only-binary=:all:
        PipText.Classified projeto = real("nk-inexistente.txt");
        assertEquals("NOT_FOUND", projeto.phase());
        assertEquals("O índice não tem o projeto nk-inexistente.", projeto.detail());

        PipText.Classified versao = real("nk-outra.txt");
        assertEquals("NOT_FOUND", versao.phase());
        assertEquals("O índice não tem a versão 1.0.0 de nk-outra. Versões no índice, só para informação (a versão declarada não é trocada): "
                + "2.1.0, 2.0.0.", versao.detail());

        PipText.Classified vazio = real("nk-vazio.txt");
        assertEquals("NOT_FOUND", vazio.phase());
        assertTrue(vazio.detail().contains("não oferece nenhum arquivo"), vazio.detail());

        PipText.Classified tags = real("nk-sotag.txt");
        assertEquals("NO_COMPATIBLE_WHEEL", tags.phase());
        assertEquals("nk-sotag==1.0.0", tags.requirement());
        assertTrue(tags.detail().contains("outro Python ou outro sistema"), tags.detail());

        PipText.Classified sdist = real("nk-sdist.txt");
        assertEquals("NO_COMPATIBLE_WHEEL", sdist.phase());
        assertTrue(sdist.detail().contains("só existe o código-fonte"), sdist.detail());

        PipText.Classified python = real("nk-pyreq.txt");
        assertEquals("NO_COMPATIBLE_WHEEL", python.phase());
        assertTrue(python.detail().contains("outra versão do Python"), python.detail());
    }

    @Test
    void aOrdemDasVersoesSegueAPep440ENaoAAlfabetica() {
        List<String> v = new java.util.ArrayList<>(List.of("2.9.0", "2.10.0", "2.10.0rc1", "2.10.0.post1", "2.10.0.dev3", "2.10.0a2", "2.10.0b1", "1.0",
                "10.0", "2.10.0.post1.dev1"));
        v.sort(PipText::compareVersions);
        assertEquals(List.of("1.0", "2.9.0", "2.10.0.dev3", "2.10.0a2", "2.10.0b1", "2.10.0rc1", "2.10.0", "2.10.0.post1.dev1", "2.10.0.post1", "10.0"), v);
        assertEquals(0, PipText.compareVersions("1.0", "1.0.0"));
        String doze = PipText.offeredText(List.of("1.0", "1.1", "1.2", "1.3", "1.4", "1.5", "1.6", "1.7", "1.8", "1.9", "1.10", "1.11"));
        assertEquals("Versões mais recentes no índice, só para informação (a versão declarada não é trocada): 1.11, 1.10, 1.9, 1.8, 1.7, 1.6, 1.5, "
                + "1.4, 1.3, 1.2 e outras mais antigas.", doze);
    }

    @Test
    void comOPypiDeVerdadeAsMesmasRegrasValem() throws Exception {
        // pypi.org (JSON simple API), 30/11/2026, pip 25.0.1 no Python 3.12 do Windows x64
        PipText.Classified projeto = real("pypi-projeto.txt");
        assertEquals("NOT_FOUND", projeto.phase());
        assertEquals("O índice não tem o projeto nekkora-projeto-inexistente-zz9.", projeto.detail());

        PipText.Classified versao = real("pypi-versao.txt");
        assertEquals("NOT_FOUND", versao.phase());
        // as MAIS RECENTES pela ordem das versoes (2.34.0.dev1 antes de 2.34.0), nao as primeiras que o pip listou (1.x, so sdist)
        assertEquals("O índice não tem a versão 99.0.0 de requests. Versões mais recentes no índice, só para informação (a versão declarada não é "
                + "trocada): 2.34.2, 2.34.1, 2.34.0, 2.34.0.dev1, 2.33.1, " + versao.detail().split("2\\.33\\.1, ")[1], versao.detail());
        assertTrue(versao.detail().endsWith(" e outras mais antigas."), "a lista e limitada: " + versao.detail());
        assertFalse(versao.detail().contains(" 1.0.0"), versao.detail());
        assertTrue(versao.detail().length() < 400, versao.detail());

        // uvloop 0.21.0 nao tem wheel para Windows: so linux/mac e o sdist. A saida traz "ResolutionImpossible" no rastro, que
        // antes era lido como conflito
        PipText.Classified tags = real("pypi-sotag.txt");
        assertEquals("NO_COMPATIBLE_WHEEL", tags.phase());
        assertEquals("uvloop==0.21.0", tags.requirement());
        assertTrue(tags.detail().contains("outro Python ou outro sistema") && tags.detail().contains("só existe o código-fonte"), tags.detail());
    }

    @Test
    void aRedeSoDecideQuandoAPaginaDoProjetoNaoVeio() {
        String retry = "WARNING: Retrying (Retry(total=4, connect=None, read=None, redirect=None, status=None)) after connection broken by "
                + "'ReadTimeoutError(\"HTTPSConnectionPool(host='pypi.org', port=443): Read timed out.\")': /simple/x/\n";
        // houve um aviso de rede, mas a pagina veio depois: a evidencia da pagina decide
        String depois = retry + "Fetched page https://pypi.org/simple/x/ as application/vnd.pypi.simple.v1+json\n"
                + "  Found link https://files.pythonhosted.org/packages/aa/x-2.0-py3-none-any.whl (from https://pypi.org/simple/x/), version: 2.0\n"
                + "ERROR: No matching distribution found for x==1.0\n";
        assertEquals("NOT_FOUND", PipText.resolution(null, depois).phase());
        // a pagina nao veio: e a rede
        assertEquals("INDEX_UNREACHABLE", PipText.resolution(null, retry + "ERROR: No matching distribution found for x==1.0\n").phase());
        // a versao pedida tem um arquivo ACEITO e mesmo assim falhou: a pagina nao explica; sem rede nem conflito, nao determinada
        String aceito = "Fetched page https://pypi.org/simple/x/ as text/html\n"
                + "  Found link https://files.pythonhosted.org/packages/aa/x-1.0.0-py3-none-any.whl (from https://pypi.org/simple/x/), version: 1.0.0\n"
                + "ERROR: No matching distribution found for x==1.0\n";
        assertEquals("OTHER", PipText.resolution(null, aceito).phase());
    }

    @Test
    void nomeEVersaoSaoComparadosNaFormaNormalizada() {
        assertEquals("foo-bar", PipText.normalizeName("Foo__Bar"));
        assertEquals("foo-bar", PipText.normalizeName("foo.-_bar"));
        assertEquals(PipText.canonicalVersion("1.0"), PipText.canonicalVersion("1.0.0"));
        assertEquals(PipText.canonicalVersion("1"), PipText.canonicalVersion("1.0"));
        assertEquals(PipText.canonicalVersion("2.9.0.post0"), PipText.canonicalVersion("2.9.0-post0"));
        assertNotEquals(PipText.canonicalVersion("0.21.0"), PipText.canonicalVersion("0.21.0b1"));
        assertNotEquals(PipText.canonicalVersion("1.10"), PipText.canonicalVersion("1.1"));
        // o mesmo projeto escrito de outro jeito no pedido: Nk_Outra==1.0 ainda e a versao inexistente de nk-outra
        String page = "Fetched page http://127.0.0.1:1/simple/nk-outra/ as text/html\n"
                + "  Found link http://127.0.0.1:1/simple/nk-outra/nk_outra-2.0.0-py3-none-any.whl#sha256=00 (from http://127.0.0.1:1/simple/nk-outra/), version: 2.0.0\n"
                + "ERROR: No matching distribution found for Nk_Outra==1.0\n";
        assertEquals("NOT_FOUND", PipText.resolution(null, page).phase());
    }

    @Test
    void aFaseDaFalhaDaInstalacao() {
        assertEquals(new PipText.Classified("HASH_MISMATCH", "requests==2.32.3"), PipText.install(null,
                "ERROR: THESE PACKAGES DO NOT MATCH THE HASHES FROM THE REQUIREMENTS FILE.\n    requests==2.32.3 from https://files/requests.whl:\n"
                        + "        Expected sha256 000\n             Got        abc\n"));
        assertEquals("NO_SPACE", PipText.install(null, "ERROR: Could not install packages due to an OSError: [Errno 28] No space left on device\n").phase());
        assertEquals("DOWNLOAD", PipText.install(null, "WARNING: Retrying ... Max retries exceeded with url\n").phase());
        assertEquals("NO_COMPATIBLE_WHEEL", PipText.install(null, "ERROR: No matching distribution found for x==1\n").phase());
        assertEquals("INSTALL", PipText.install(null, "ERROR: falhou\n").phase());
    }

    @Test
    void oRegistroSaiSemSegredosEComNoMaximo64KiB() {
        String raw = "Looking in indexes: https://usuario:senha-secreta@indice.exemplo/simple\n"
                + "Authorization: Bearer abcdefghijklmnop\n"
                + "proxy-authorization: Basic dXN1YXJpbzpzZW5oYQ==\n"
                + "token=abc123segredo api_key: zzzsegredo\n"
                + "https://indice.exemplo/arquivo.whl?token=xyzsegredo&x=1\n"
                + "credencial nka1.org.cred.segredo\n";
        String clean = PipText.log(raw);
        for (String secret : new String[] {"senha-secreta", "abcdefghijklmnop", "dXN1YXJpbzpzZW5oYQ==", "abc123segredo", "zzzsegredo", "xyzsegredo",
                "nka1.org.cred.segredo", "usuario:"}) {
            assertFalse(clean.contains(secret), secret + " em: " + clean);
        }
        assertTrue(clean.contains("https://[removido]@indice.exemplo/simple"), clean);
        StringBuilder big = new StringBuilder();
        for (int i = 0; i < 20_000; i++) {
            big.append("linha ").append(i).append(" é longa o suficiente\n");
        }
        String cut = PipText.log(big.toString());
        assertTrue(cut.getBytes(StandardCharsets.UTF_8).length <= PipText.MAX_LOG);
        assertTrue(cut.startsWith("linha 0 ") && cut.contains("registro cortado") && cut.strip().endsWith("linha 19999 é longa o suficiente"));
        String summary = PipText.summary("Resumo.", "x".repeat(2000) + "\nERROR: " + "y".repeat(1000));
        assertTrue(summary.length() <= 500, String.valueOf(summary.length()));
    }
}
