package com.nekkora.client.env;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * O que o aplicativo le do que o {@code pip} escreveu: a CLASSIFICACAO da falha (fase do contrato e o item a que ela se refere)
 * e a REMOCAO de segredos do registro do preparo antes de ele sair deste computador. Nenhum texto do pip decide sucesso: sucesso
 * e o codigo de saida zero mais as conferencias do proprio aplicativo.
 */
final class PipText {

    static final String MARK = "[removido]";
    /** Tamanho maximo do registro do preparo enviado a Platform (64 KiB, em bytes UTF-8). */
    static final int MAX_LOG = 64 * 1024;
    static final int MAX_SUMMARY = 500;

    private static final Pattern NO_MATCH = Pattern.compile("No matching distribution found for ([^\\s;]+)");
    private static final Pattern NOT_FOUND = Pattern.compile("Could not fetch URL \\S+: 404 Client Error");
    private static final Pattern CONFLICT = Pattern.compile("ResolutionImpossible|conflicting dependencies|Cannot install .+ because these package versions");
    private static final Pattern NETWORK = Pattern.compile("(?i)NewConnectionError|ConnectTimeoutError|ReadTimeoutError|Max retries exceeded|Failed to establish a new connection"
            + "|getaddrinfo failed|Name or service not known|No connection could be made|Connection refused|Network is unreachable|ProxyError|SSLError"
            + "|connection broken by|Connection aborted|Temporary failure in name resolution|RemoteDisconnected|BadStatusLine|ProtocolError|IncompleteRead");
    private static final Pattern HASH = Pattern.compile("THESE PACKAGES DO NOT MATCH THE HASHES");
    private static final Pattern HASH_ITEM = Pattern.compile("(?m)^\\s+([A-Za-z0-9][A-Za-z0-9._-]*==\\S+) from \\S+");
    private static final Pattern NO_SPACE = Pattern.compile("(?i)No space left on device|Errno 28|There is not enough space on the disk|not enough space");

    private static final Pattern URL_CREDENTIALS = Pattern.compile("(?i)(://)[^/@\\s:]+(?::[^/@\\s]*)?@");
    private static final Pattern MACHINE_SECRET = Pattern.compile("nk[ap]1\\.[A-Za-z0-9._~-]+");
    private static final Pattern AUTHORIZATION = Pattern.compile("(?i)\\b((?:proxy-)?authorization)\\b(\\s*[:=]\\s*)(?!\\[removido\\])(?:\\S+)(?:[ \\t]+(?!\\[removido\\])\\S+)?");
    private static final Pattern BEARER = Pattern.compile("(?i)\\b(bearer|basic)[ \\t]+(?!\\[removido\\])[A-Za-z0-9._~+/=-]{8,}");
    private static final Pattern NAMED_SECRET = Pattern.compile("(?i)\\b((?:access[_-]?)?token|secret|api[_-]?key|passw(?:or)?d|senha)\\b(\\s*[:=]\\s*)(?!\\[removido\\])\\S+");
    private static final Pattern QUERY_SECRET = Pattern.compile("(?i)([?&](?:token|key|signature|sig|access_token|password)=)[^&\\s]+");

    private PipText() {
    }

    /**
     * O que a falha foi: a fase do contrato, o item (pode ser nulo) e, quando o pip deu evidencia, a frase que explica a causa
     * ({@code detail}, pode ser nula). A frase sai deste computador no resumo; nunca traz texto livre do pip.
     */
    record Classified(String phase, String requirement, String detail) {
        Classified(String phase, String requirement) {
            this(phase, requirement, null);
        }
    }

    /**
     * Classifica a falha de uma RESOLUCAO (pip com {@code -vv --dry-run --report}). AMBIENTE-PYTHON-002: "No matching distribution"
     * nao e mais lido sozinho. Com a pagina do projeto que falhou buscada (ou recusada com 404), a evidencia do {@code -vv} decide
     * ({@link #evidence}): projeto inexistente, versao inexistente ou sem arquivo para esta maquina. Sem essa evidencia, rede e
     * conflito decidem como antes, e o "nao achou" sem evidencia fica OTHER, dito como causa nao determinada.
     */
    static Classified resolution(Path output, String tail) {
        String all = scan(output, tail);
        Matcher m = NO_MATCH.matcher(all);
        String req = m.find() ? clean(m.group(1)) : null;
        if (req != null) {
            Classified c = evidence(all, req);
            if (c != null) {
                return c;
            }
        }
        if (NETWORK.matcher(all).find()) {
            return new Classified("INDEX_UNREACHABLE", null);
        }
        if (CONFLICT.matcher(all).find()) {
            return new Classified("RESOLUTION_CONFLICT", null);
        }
        if (req != null) {
            return new Classified("OTHER", req, "Não foi possível determinar por que " + req
                    + " não pôde ser resolvida: o pip não mostrou se faltava o projeto, a versão ou um arquivo compatível.");
        }
        return new Classified("OTHER", null);
    }

    // as linhas do pip -vv que servem de evidencia (conferidas com o pip 25.0.1 contra um indice local)
    private static final Pattern FETCHED = Pattern.compile("(?m)^\\s*Fetched page (\\S+) as ");
    private static final Pattern PAGE_404 = Pattern.compile("Could not fetch URL (\\S+?):? 404 ");
    private static final Pattern FOUND_LINK = Pattern.compile("(?m)^\\s*Found link (\\S+) ");
    private static final Pattern SKIPPED = Pattern.compile("(?m)^\\s*(?:Skipping link: |Link requires a different Python)(.*)$");
    private static final Pattern URL = Pattern.compile("(?:https?|file)://[^\\s)]+");
    private static final Pattern FILE = Pattern.compile("(?i)^(.+?)\\.(whl|tar\\.gz|zip|tar\\.bz2|tgz)$");
    private static final Pattern SDIST = Pattern.compile("^(.+)-([0-9][^-]*)$");
    private static final Pattern RELEASE = Pattern.compile("^([0-9]+(?:\\.[0-9]+)*)(.*)$");

    /** Um arquivo citado pelo pip: projeto e versao lidos do NOME do arquivo (wheel ou sdist). */
    private record Dist(String project, String version) {
    }

    /**
     * A evidencia do {@code -vv} sobre o item {@code req} ({@code nome==versao}) que o pip nao achou. Nulo quando a pagina do
     * projeto nao aparece buscada nem recusada (sem evidencia: quem chama decide pela rede ou pela incerteza).
     * <ul>
     * <li>a pagina do projeto deu 404: NOT_FOUND, o projeto nao existe no indice;</li>
     * <li>a pagina veio e nenhum arquivo e da versao pedida: NOT_FOUND, a versao nao existe (com as versoes oferecidas);</li>
     * <li>ha arquivos da versao, todos recusados (tags do wheel, so codigo-fonte, outro Python): NO_COMPATIBLE_WHEEL;</li>
     * <li>ha um arquivo da versao aceito e mesmo assim falhou: nulo (o motivo e outro).</li>
     * </ul>
     */
    static Classified evidence(String all, String req) {
        String[] nv = req.replaceAll("\\[.*?]", "").split("==", 2);
        if (nv.length != 2 || nv[0].isBlank() || nv[1].isBlank()) {
            return null;
        }
        String name = nv[0].strip();
        String asked = nv[1].strip();
        String project = normalizeName(name);
        String version = canonicalVersion(asked);
        Matcher nf = PAGE_404.matcher(all);
        while (nf.find()) {
            if (project.equals(pageProject(nf.group(1)))) {
                return new Classified("NOT_FOUND", req, "O índice não tem o projeto " + name + ".");
            }
        }
        boolean fetched = false;
        Matcher f = FETCHED.matcher(all);
        while (!fetched && f.find()) {
            fetched = project.equals(pageProject(f.group(1)));
        }
        if (!fetched) {
            return null;
        }
        java.util.Set<String> offered = new java.util.LinkedHashSet<>();
        java.util.Set<String> accepted = new java.util.HashSet<>();
        java.util.Set<String> reasons = new java.util.LinkedHashSet<>();
        Matcher fl = FOUND_LINK.matcher(all);
        while (fl.find()) {
            Dist d = dist(fl.group(1));
            if (d != null && d.project().equals(project)) {
                offered.add(d.version());
                accepted.add(canonicalVersion(d.version()));
            }
        }
        Matcher sk = SKIPPED.matcher(all);
        while (sk.find()) {
            String line = sk.group(1);
            Matcher u = URL.matcher(line);
            Dist d = null;
            while (d == null && u.find()) {
                d = dist(u.group());
            }
            if (d == null || !d.project().equals(project)) {
                continue;
            }
            offered.add(d.version());
            if (canonicalVersion(d.version()).equals(version)) {
                if (line.contains("wheel's tags")) {
                    reasons.add("os wheels existentes são para outro Python ou outro sistema");
                } else if (line.contains("No sources permitted") || line.contains("No binaries permitted")) {
                    reasons.add("só existe o código-fonte (sdist), e o preparo aceita apenas wheels já compilados");
                } else if (sk.group().contains("requires a different Python") || line.contains("Requires-Python")) {
                    reasons.add("os arquivos exigem outra versão do Python");
                } else {
                    reasons.add("os arquivos existentes foram recusados pelo pip");
                }
            }
        }
        if (accepted.contains(version)) {
            return null;
        }
        if (!reasons.isEmpty()) {
            return new Classified("NO_COMPATIBLE_WHEEL", req,
                    "O índice tem " + name + " " + asked + ", mas nenhum arquivo serve para este computador: " + String.join("; ", reasons) + ".");
        }
        if (offered.stream().anyMatch(v -> canonicalVersion(v).equals(version))) {
            return null;
        }
        if (offered.isEmpty()) {
            return new Classified("NOT_FOUND", req, "O índice tem o projeto " + name + ", mas não oferece nenhum arquivo dele: a versão " + asked
                    + " não está disponível.");
        }
        return new Classified("NOT_FOUND", req, "O índice não tem a versão " + asked + " de " + name + ". " + offeredText(offered));
    }

    /** O projeto de uma pagina "simple" ({@code .../simple/<projeto>/}), normalizado; nulo se o endereco nao tem esse formato. */
    private static String pageProject(String url) {
        String u = url.replaceAll("[#?].*$", "");
        while (u.endsWith("/")) {
            u = u.substring(0, u.length() - 1);
        }
        int at = u.lastIndexOf('/');
        return at < 0 ? null : normalizeName(u.substring(at + 1));
    }

    /** Projeto e versao do nome de um arquivo de distribuicao citado num endereco; nulo se nao for um arquivo. */
    private static Dist dist(String url) {
        String u = url.replaceAll("[#?].*$", "");
        String file = u.substring(u.lastIndexOf('/') + 1);
        file = percentDecoded(file);
        if (file == null) {
            return null;
        }
        Matcher fm = FILE.matcher(file);
        if (!fm.matches()) {
            return null;
        }
        String base = fm.group(1);
        if (fm.group(2).equalsIgnoreCase("whl")) {
            String[] p = base.split("-");
            return p.length >= 5 ? new Dist(normalizeName(p[0]), p[1]) : null;
        }
        Matcher v = SDIST.matcher(base);
        return v.matches() ? new Dist(normalizeName(v.group(1)), v.group(2)) : null;
    }

    /** O nome do arquivo com os {@code %XX} do endereco desfeitos (ex.: {@code %2B} = {@code +}); nulo se mal formado. Sem rede. */
    private static String percentDecoded(String s) {
        java.io.ByteArrayOutputStream b = new java.io.ByteArrayOutputStream();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '%') {
                if (i + 2 >= s.length()) {
                    return null;
                }
                int h = Character.digit(s.charAt(i + 1), 16);
                int l = Character.digit(s.charAt(i + 2), 16);
                if (h < 0 || l < 0) {
                    return null;
                }
                b.write(h * 16 + l);
                i += 2;
            } else {
                byte[] u = String.valueOf(c).getBytes(StandardCharsets.UTF_8);
                b.write(u, 0, u.length);
            }
        }
        return b.toString(StandardCharsets.UTF_8);
    }

    /** Nome de distribuicao normalizado (PEP 503). */
    static String normalizeName(String name) {
        return name.strip().toLowerCase(java.util.Locale.ROOT).replaceAll("[-_.]+", "-");
    }

    /**
     * Forma aproximada da PEP 440 so para comparar versoes: sem caixa, sem o "v" inicial, zeros finais do lancamento tirados
     * ({@code 1.0} = {@code 1.0.0} = {@code 1}) e separadores do sufixo ignorados ({@code 2.0-post1} = {@code 2.0.post1}).
     */
    static String canonicalVersion(String v) {
        String s = v.strip().toLowerCase(java.util.Locale.ROOT);
        if (s.startsWith("v")) {
            s = s.substring(1);
        }
        Matcher m = RELEASE.matcher(s);
        if (!m.matches()) {
            return s;
        }
        String release = m.group(1);
        while (release.endsWith(".0")) {
            release = release.substring(0, release.length() - 2);
        }
        return release + m.group(2).replaceAll("[-_.]", "");
    }

    /**
     * As versoes que o indice oferece, so para informacao (a versao declarada nao e trocada): as {@value #OFFERED_SHOWN} mais
     * recentes pela ordem das versoes (PEP 440, {@link #compareVersions}), nao pela ordem em que o pip as listou nem pela
     * alfabetica.
     */
    static String offeredText(java.util.Collection<String> offered) {
        List<String> sorted = new java.util.ArrayList<>(new java.util.LinkedHashSet<>(offered));
        sorted.sort((a, b) -> compareVersions(b, a));
        boolean more = sorted.size() > OFFERED_SHOWN;
        List<String> shown = more ? sorted.subList(0, OFFERED_SHOWN) : sorted;
        return (more ? "Versões mais recentes no índice" : "Versões no índice") + ", só para informação (a versão declarada não é trocada): "
                + String.join(", ", shown) + (more ? " e outras mais antigas" : "") + ".";
    }

    static final int OFFERED_SHOWN = 10;
    private static final Pattern SUFFIX = Pattern.compile("^(?:(a|b|rc)([0-9]*))?(?:post([0-9]*))?(?:dev([0-9]*))?$");

    /**
     * Ordem das versoes (PEP 440, sem epocas nem versoes locais): o lancamento numero a numero ({@code 2.10} depois de
     * {@code 2.9}); no mesmo lancamento, dev &lt; a &lt; b &lt; rc &lt; final &lt; post. Um sufixo que nao segue a PEP 440 fica
     * antes de todos os do mesmo lancamento.
     */
    static int compareVersions(String a, String b) {
        String ca = canonicalVersion(a);
        String cb = canonicalVersion(b);
        Matcher ma = RELEASE.matcher(ca);
        Matcher mb = RELEASE.matcher(cb);
        if (!ma.matches() || !mb.matches()) {
            return ma.matches() == mb.matches() ? ca.compareTo(cb) : ma.matches() ? 1 : -1;
        }
        String[] ra = ma.group(1).split("\\.");
        String[] rb = mb.group(1).split("\\.");
        for (int i = 0; i < Math.max(ra.length, rb.length); i++) {
            int c = new java.math.BigInteger(i < ra.length ? ra[i] : "0").compareTo(new java.math.BigInteger(i < rb.length ? rb[i] : "0"));
            if (c != 0) {
                return c;
            }
        }
        long[] ka = suffixKey(ma.group(2));
        long[] kb = suffixKey(mb.group(2));
        for (int i = 0; i < ka.length; i++) {
            int c = Long.compare(ka[i], kb[i]);
            if (c != 0) {
                return c;
            }
        }
        return 0;
    }

    /** {fase da pre (dev isolada -2, a 0, b 1, rc 2, final 3; fora da PEP -3), numero dela, post (-1 = nenhuma), dev (MAX = nenhuma)}. */
    private static long[] suffixKey(String suffix) {
        Matcher m = SUFFIX.matcher(suffix);
        if (!m.matches()) {
            return new long[] {-3, 0, -1, Long.MAX_VALUE};
        }
        long pre = m.group(1) == null ? 3 : switch (m.group(1)) {
            case "a" -> 0;
            case "b" -> 1;
            default -> 2;
        };
        long preN = m.group(2) == null || m.group(2).isEmpty() ? 0 : Long.parseLong(m.group(2));
        long post = m.group(3) == null ? -1 : m.group(3).isEmpty() ? 0 : Long.parseLong(m.group(3));
        long dev = m.group(4) == null ? Long.MAX_VALUE : m.group(4).isEmpty() ? 0 : Long.parseLong(m.group(4));
        if (m.group(1) == null && m.group(3) == null && m.group(4) != null) {
            pre = -2;
        }
        return new long[] {pre, preN, post, dev};
    }

    /** Classifica a falha de uma INSTALACAO do lock ({@code --no-deps --require-hashes}). */
    static Classified install(Path output, String tail) {
        String all = scan(output, tail);
        if (HASH.matcher(all).find()) {
            Matcher item = HASH_ITEM.matcher(all.substring(all.indexOf("THESE PACKAGES DO NOT MATCH THE HASHES")));
            return new Classified("HASH_MISMATCH", item.find() ? clean(item.group(1)) : null);
        }
        if (NO_SPACE.matcher(all).find()) {
            return new Classified("NO_SPACE", null);
        }
        if (NETWORK.matcher(all).find()) {
            return new Classified("DOWNLOAD", null);
        }
        Matcher m = NO_MATCH.matcher(all);
        if (m.find()) {
            return new Classified("NO_COMPATIBLE_WHEEL", clean(m.group(1)));
        }
        return new Classified("INSTALL", null);
    }

    /** Espaco em disco acabou? */
    static boolean noSpace(String text) {
        return NO_SPACE.matcher(text).find();
    }

    /**
     * Le o arquivo de saida inteiro (ate 8 MiB) para a classificacao: as mensagens de rede do {@code pip -v} podem estar no comeco
     * e o veredito no fim. Sem arquivo, so o fim ja lido.
     */
    private static String scan(Path output, String tail) {
        if (output == null) {
            return tail == null ? "" : tail;
        }
        StringBuilder b = new StringBuilder();
        try (BufferedReader r = new BufferedReader(new java.io.InputStreamReader(Files.newInputStream(output),
                StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPLACE).onUnmappableCharacter(CodingErrorAction.REPLACE)))) {
            String line;
            while ((line = r.readLine()) != null && b.length() < 8 * 1024 * 1024) {
                // so as linhas que podem decidir: avisos, erros e as de busca de pagina
                if (line.contains("ERROR") || line.contains("WARNING") || line.contains("Could not") || line.contains("Error") || line.contains("Errno")
                        || line.contains("No matching") || line.contains("THESE PACKAGES") || line.contains(" from ") || line.contains("Expected")
                        || line.contains("space") || line.contains("Fetched page") || line.contains("Found link") || line.contains("Skipping link")
                        || line.contains("Link requires")) {
                    b.append(line).append('\n');
                }
            }
        } catch (IOException | RuntimeException e) {
            return tail == null ? "" : tail;
        }
        return b.toString();
    }

    /** Um item como o pip o citou, sem pontuacao em volta; limitado para nao virar texto livre. */
    private static String clean(String s) {
        String t = s.replaceAll("^[\"'(]+|[\"'),.:]+$", "");
        return t.length() > 200 ? t.substring(0, 200) : t;
    }

    /**
     * O resumo da falha para a Platform (ate 500 caracteres, sem segredos): as linhas de erro do fim da saida, ou o texto dado.
     */
    static String summary(String fallback, String tail) {
        StringBuilder b = new StringBuilder();
        if (tail != null) {
            for (String line : tail.split("\\R")) {
                String l = line.strip();
                if (l.startsWith("ERROR:") || l.startsWith("error:") || l.contains("Error:")) {
                    b.append(b.length() == 0 ? "" : " ").append(l);
                }
            }
        }
        String text = b.length() == 0 ? fallback : fallback + " " + b;
        text = redact(text).replaceAll("\\p{Cntrl}", " ").replaceAll(" {2,}", " ").strip();
        return text.length() > MAX_SUMMARY ? text.substring(0, MAX_SUMMARY - 1) + "…" : text;
    }

    /** Tira do texto o que nunca sai deste computador: credenciais em URL, cabecalhos de autorizacao, tokens e senhas. */
    static String redact(String text) {
        if (text == null) {
            return "";
        }
        String s = URL_CREDENTIALS.matcher(text).replaceAll("$1" + Matcher.quoteReplacement(MARK) + "@");
        s = MACHINE_SECRET.matcher(s).replaceAll(Matcher.quoteReplacement(MARK));
        s = AUTHORIZATION.matcher(s).replaceAll("$1$2" + Matcher.quoteReplacement(MARK));
        s = BEARER.matcher(s).replaceAll("$1 " + Matcher.quoteReplacement(MARK));
        s = NAMED_SECRET.matcher(s).replaceAll("$1$2" + Matcher.quoteReplacement(MARK));
        return QUERY_SECRET.matcher(s).replaceAll("$1" + Matcher.quoteReplacement(MARK));
    }

    /**
     * O registro do preparo como vai para a Platform: sem segredos, sem caracteres de controle (fora a quebra de linha e a
     * tabulacao) e com no maximo {@link #MAX_LOG} bytes. Passando do limite, fica o comeco e o fim, com o corte dito no meio.
     */
    static String log(String text) {
        String s = redact(text).replace("\r\n", "\n").replace('\r', '\n').replaceAll("[\\p{Cntrl}&&[^\n\t]]", "�");
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        if (b.length <= MAX_LOG) {
            return s;
        }
        String cut = "\n[... registro cortado no limite de 64 KiB ...]\n";
        int room = MAX_LOG - cut.getBytes(StandardCharsets.UTF_8).length - 8;
        String head = utf8Prefix(s, room / 4);
        String tail = utf8Suffix(s, room - head.getBytes(StandardCharsets.UTF_8).length);
        return head + cut + tail;
    }

    private static String utf8Prefix(String s, int bytes) {
        int used = 0;
        int i = 0;
        while (i < s.length()) {
            int cp = s.codePointAt(i);
            int n = new String(Character.toChars(cp)).getBytes(StandardCharsets.UTF_8).length;
            if (used + n > bytes) {
                break;
            }
            used += n;
            i += Character.charCount(cp);
        }
        return s.substring(0, i);
    }

    private static String utf8Suffix(String s, int bytes) {
        int used = 0;
        int i = s.length();
        while (i > 0) {
            int cp = s.codePointBefore(i);
            int n = new String(Character.toChars(cp)).getBytes(StandardCharsets.UTF_8).length;
            if (used + n > bytes) {
                break;
            }
            used += n;
            i -= Character.charCount(cp);
        }
        return s.substring(i);
    }
}
