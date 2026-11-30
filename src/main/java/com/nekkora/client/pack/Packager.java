package com.nekkora.client.pack;

import com.nekkora.client.pack.ImportProblem.Code;
import com.nekkora.client.pack.ImportedProject.Kind;
import com.nekkora.client.pack.ImportedProject.ProjectFile;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;
import java.util.zip.Deflater;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * AGENT-PACOTES-001: gera o pacote Python EXTERNO ({@code nekkora-external.json}, {@code nekkora-agent/external-python-package}
 * 1.0.0) a partir do ZIP importado. O descritor tem o mesmo texto que o empacotador Python gera (mesma ordem de campos,
 * mesma indentacao) e a impressao e calculada pela MESMA funcao do validador ({@link ExecutionPackage#externalFingerprint}).
 * <p>
 * Gravacao: arquivo temporario {@code ....parcial} na pasta escolhida -> conferencia do arquivo gravado pelo validador real
 * ({@link SafeZip} + {@link ExecutionPackage#inspect}, impressao igual a calculada) -> troca de nome. So depois da troca o
 * pacote existe com o nome final; uma falha (disco cheio, arquivo em uso, cancelamento, queda) deixa no maximo o temporario,
 * que nunca tem o nome de um pacote pronto. O ZIP de origem nao e tocado; um arquivo existente so e substituido com
 * {@code overwrite} (consentimento da pessoa).
 * <p>
 * AGENT-CLIENT-PACOTES-001: o projeto tambem pode ter sido aberto de uma PASTA ({@link ProjectImporter#openFolder}) e o
 * destino pode ser um arquivo escolhido pela pessoa ({@link #writeTo}). O formato, o descritor e a impressao sao os
 * mesmos; so mudam a conferencia da origem (cada arquivo incluido, por tamanho, data e conteudo) e os textos de recusa.
 * Quando a pasta ja tem um {@code nekkora-external.json} valido e o plano pede exatamente o que ele declara, o descritor
 * existente e reaproveitado byte a byte (mesma impressao digital); senao um descritor novo vai so para o ZIP - o da pasta
 * nunca e regravado.
 */
public final class Packager {
    private Packager() {}

    static final Pattern NAME = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,79}");
    static final Pattern SEMVER = Pattern.compile("[0-9]{1,4}\\.[0-9]{1,4}\\.[0-9]{1,6}");
    /** Regra da identidade de conteudo LOCAL (ver {@link #contentIdentity}); nunca enviada a Platform. */
    public static final String CONTENT_RULE = "nekkora-agent/external-python-content/1";

    /** Arquivo fora do pacote e o motivo. */
    public record Excluded(String path, InclusionRules.Rule rule) {}

    /**
     * O pacote que SERIA gerado (nada gravado): descritor, arquivos, impressao e identidade de conteudo.
     *
     * @param descriptor bytes do {@code nekkora-external.json}
     * @param files caminho -> hash dos arquivos incluidos (ordem do descritor)
     * @param fingerprint impressao {@code sha256:...} pela regra {@code external-python-fingerprint/1}
     * @param contentIdentity identidade de conteudo local (sem nome, versao declarada e gerador)
     * @param excluded arquivos fora, com o motivo
     * @param warned arquivos incluidos cujo nome sugere credencial
     * @param bytes total do conteudo incluido
     */
    public record Preview(byte[] descriptor, Map<String, String> files, String fingerprint, String contentIdentity, List<Excluded> excluded,
                          List<String> warned, long bytes, PackagePlan plan) {}

    /** O pacote gravado e conferido. {@code sha256}: os bytes do ZIP (medida do artefato, nunca comparada com a impressao). */
    public record Built(Path zip, String fingerprint, String sha256, String contentIdentity, String name, String version, String entry, int files,
                        long size) {}

    /** Abre o fluxo do temporario (ponto de teste: disco cheio, arquivo em uso). */
    @FunctionalInterface
    interface Opener {
        OutputStream open(Path tmp) throws IOException;

        Opener FILES = tmp -> Files.newOutputStream(tmp, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING);
    }

    static Opener opener = Opener.FILES;
    /** Ponto de teste: chamado depois da conferencia, antes da troca de nome. */
    static Runnable beforeMove = () -> {};

    public static Preview preview(ImportedProject p, PackagePlan plan) throws ImportProblem {
        return preview(p, plan, PackagePlan.GENERATOR);
    }

    /** {@code generator}: declaracao do descritor (os testes de equivalencia usam a do empacotador Python). */
    static Preview preview(ImportedProject p, PackagePlan plan, String generator) throws ImportProblem {
        switch (p.kind()) {
            case CONFLICT -> throw new ImportProblem(Code.DESCRIPTOR_CONFLICT);
            case EXTERNAL_INVALID -> throw first(p, Code.EXTERNAL_INVALID);
            case UNSUPPORTED_PACKAGE -> throw new ImportProblem(Code.FORMAT_UNSUPPORTED);
            case EXTERNAL_PACKAGE -> {
                if (!plan.rebuild()) throw new ImportProblem(Code.ALREADY_PACKAGE);
            }
            case CODE -> {
                if (!p.blockers().isEmpty()) throw p.blockers().get(0);
            }
        }
        if (plan.name() == null || !NAME.matcher(plan.name()).matches()) throw new ImportProblem(Code.NAME_INVALID);
        if (plan.version() == null || !SEMVER.matcher(plan.version()).matches()) throw new ImportProblem(Code.VERSION_INVALID);
        // sem requisito (nulo) e permitido: o pacote sai sem restricao de Python declarada (descritor 1.1)
        if (plan.python() != null && !ExecutionPackage.validPythonRequirement(plan.python())) throw new ImportProblem(Code.PYTHON_INVALID);
        Set<String> seen = new HashSet<>();
        for (String d : plan.dependencies()) {
            if (!ExecutionPackage.validDependency(d) || !seen.add(ExecutionPackage.normalized(d.replaceAll("\\[.*", "").split("==", 2)[0]))) {
                throw new ImportProblem(Code.DEPENDENCY_INVALID, ZipNames.display(d));
            }
            if (seen.size() > 200) throw new ImportProblem(Code.DEPENDENCY_INVALID);
        }
        boolean sameAsExisting = p.kind() == Kind.EXTERNAL_PACKAGE && p.existing().dependencies().equals(plan.dependencies());
        if (p.declarations().dependenciesNeedConfirmation() && !plan.dependenciesConfirmed() && !sameAsExisting) {
            throw new ImportProblem(Code.DEPENDENCIES_UNCONFIRMED);
        }
        Map<String, String> files = new TreeMap<>();
        List<Excluded> excluded = new ArrayList<>();
        List<String> warned = new ArrayList<>();
        List<String> outside = new ArrayList<>();
        long bytes = 0;
        for (ProjectFile f : p.files()) {
            InclusionRules.Rule r = f.rule();
            boolean in;
            switch (r) {
                case DESCRIPTOR -> {
                    continue;
                }
                case ENVIRONMENT, SECRET, TOOLING -> {
                    if (plan.includeData().contains(f.path())) throw new ImportProblem(Code.FORBIDDEN_INCLUDED, ZipNames.display(f.path()));
                    in = false;
                }
                // numa pasta, um arquivo de dados so foi copiado se o descritor existente o lista
                case DATA -> in = plan.includeData().contains(f.path()) && (!p.fromFolder() || p.folder().stamps().containsKey(f.path()));
                default -> in = !plan.exclude().contains(f.path());
            }
            if (!in) {
                excluded.add(new Excluded(f.path(), plan.exclude().contains(f.path()) ? InclusionRules.Rule.INCLUDE : r));
                continue;
            }
            if (!f.contractSafe()) {
                outside.add(f.path());
                continue;
            }
            if (!f.path().contains("/") && (f.path().equals(ExecutionPackage.STUDIO_MANIFEST) || f.path().equals(ExecutionPackage.LAB_DESCRIPTOR))) {
                throw new ImportProblem(Code.RESERVED_ROOT_NAME);
            }
            if (r == InclusionRules.Rule.INCLUDE_WARNED) warned.add(f.path());
            files.put(f.path(), f.hash());
            bytes += f.size();
        }
        if (!outside.isEmpty()) {
            throw new ImportProblem(Code.NAME_OUTSIDE_CONTRACT, ZipNames.display(outside.get(0)) + (outside.size() > 1 ? " e mais " + (outside.size() - 1) : ""));
        }
        // o que a pessoa mandou entrar e nao esta na pasta (o arquivo de dependencias escolhido fora dela): so esse arquivo,
        // num nome livre e aceito pelo formato; nunca por cima de um arquivo do projeto
        for (Map.Entry<String, byte[]> x : new TreeMap<>(plan.extraFiles()).entrySet()) {
            String rel = x.getKey();
            if (!ZipNames.contractSafe(rel) || rel.contains("/") || ExecutionPackage.forbidden(rel) || rel.equals(ExecutionPackage.EXTERNAL_DESCRIPTOR)
                    || rel.equals(ExecutionPackage.STUDIO_MANIFEST) || rel.equals(ExecutionPackage.LAB_DESCRIPTOR)) {
                throw new ImportProblem(Code.NAME_OUTSIDE_CONTRACT, ZipNames.display(rel));
            }
            for (ProjectFile f : p.files()) {
                if (ZipNames.collisionKey(f.path()).equals(ZipNames.collisionKey(rel))) throw new ImportProblem(Code.REQUIREMENTS_COLLISION, ZipNames.display(rel));
            }
            files.put(rel, ExecutionPackage.fileHash(x.getValue()));
            bytes += x.getValue().length;
        }
        String entry = plan.entry();
        if (entry == null || !entry.endsWith(".py") || !p.pythonFiles().contains(entry) || !files.containsKey(entry)) {
            throw new ImportProblem(Code.ENTRY_INVALID);
        }
        if (files.size() > ZipLimits.PACKAGE_FILES || bytes > ZipLimits.PACKAGE_BYTES) throw new ImportProblem(Code.PACKAGE_LIMIT);
        byte[] descriptor = descriptor(plan, files, generator);
        if (p.fromFolder() && p.kind() == Kind.EXTERNAL_PACKAGE && sameAsExisting(p.existing(), plan, files)) {
            // o descritor da pasta ja diz exatamente isto: e ele que vai para o ZIP, sem mudar um byte (mesma impressao)
            try {
                descriptor = Files.readAllBytes(p.root().resolve(ExecutionPackage.EXTERNAL_DESCRIPTOR));
            } catch (IOException e) {
                throw Io.work(e, p.workDir());
            }
        }
        return new Preview(descriptor, files, ExecutionPackage.externalFingerprint(descriptor, files), contentIdentity(plan.entry(), plan.python(),
                plan.dependencies(), files), excluded, warned, bytes, plan);
    }

    /** O plano pede exatamente o pacote que o descritor existente declara (metadados e arquivos)? */
    private static boolean sameAsExisting(ExecutionPackage existing, PackagePlan plan, Map<String, String> files) {
        return existing.name().equals(plan.name()) && existing.packageVersion().equals(plan.version()) && existing.entry().equals(plan.entry())
                && java.util.Objects.equals(existing.pythonRequirement(), plan.python()) && existing.dependencies().equals(plan.dependencies())
                && existing.files().equals(files);
    }

    private static ImportProblem first(ImportedProject p, Code fallback) {
        return p.blockers().isEmpty() ? new ImportProblem(fallback) : p.blockers().get(0);
    }

    /**
     * Identidade de conteudo LOCAL: o que o pacote executa e exige, SEM nome, versao declarada e gerador. A impressao inclui o
     * descritor (e, nele, a versao), entao dois pacotes com o mesmo codigo e versoes diferentes tem impressoes diferentes;
     * comparar pela impressao seria circular. Esta identidade responde so "o conteudo e o mesmo?" (recompactar o ZIP ou mudar
     * a data nao a muda). Nunca autoriza nada: aprovacao e autorizacao continuam pela impressao.
     */
    public static String contentIdentity(String entry, String python, List<String> dependencies, Map<String, String> files) {
        StringBuilder b = new StringBuilder(CONTENT_RULE).append('\n');
        b.append("entry\t").append(entry).append('\n').append("python\t").append(python == null ? "" : python).append('\n');
        List<String> deps = new ArrayList<>();
        for (String d : dependencies) {
            String[] nv = d.split("==", 2);
            String extras = nv[0].contains("[") ? nv[0].substring(nv[0].indexOf('[')) : "";
            deps.add(ExecutionPackage.legacyNormalized(nv[0].replaceAll("\\[.*", "")) + extras.toLowerCase(java.util.Locale.ROOT) + "==" + nv[1]);
        }
        deps.stream().sorted().forEach(d -> b.append("dependency\t").append(d).append('\n'));
        new TreeMap<>(files).forEach((k, v) -> b.append("file\t").append(k).append('\t').append(v).append('\n'));
        return "sha256:" + HexFormat.of().formatHex(ProjectImporter.sha256().digest(b.toString().getBytes(StandardCharsets.UTF_8)));
    }

    /** Mesmo texto do {@code json.dumps(..., ensure_ascii=False, indent=2) + "\n"} do empacotador Python. */
    static byte[] descriptor(PackagePlan plan, Map<String, String> files, String generator) {
        StringBuilder b = new StringBuilder("{\n");
        field(b, "schema", ExecutionPackage.EXTERNAL_SCHEMA);
        // 1.0.0 como sempre; 1.1.0 so quando o pacote nao declara Python ou pede uma versao exata (so existem na 1.1)
        field(b, "version", ExecutionPackage.descriptorVersionFor(plan.python()));
        field(b, "name", plan.name());
        field(b, "packageVersion", plan.version());
        field(b, "entry", plan.entry());
        if (plan.python() != null) field(b, "python", plan.python());
        if (plan.dependencies().isEmpty()) {
            b.append("  \"dependencies\": [],\n");
        } else {
            b.append("  \"dependencies\": [\n");
            for (int i = 0; i < plan.dependencies().size(); i++) {
                b.append("    ").append(quote(plan.dependencies().get(i))).append(i + 1 < plan.dependencies().size() ? ",\n" : "\n");
            }
            b.append("  ],\n");
        }
        b.append("  \"files\": {\n");
        int i = 0;
        for (Map.Entry<String, String> e : files.entrySet()) {
            b.append("    ").append(quote(e.getKey())).append(": ").append(quote(e.getValue())).append(++i < files.size() ? ",\n" : "\n");
        }
        b.append("  },\n");
        b.append("  \"generator\": ").append(quote(generator)).append("\n}\n");
        return b.toString().getBytes(StandardCharsets.UTF_8);
    }

    private static void field(StringBuilder b, String k, String v) {
        b.append("  ").append(quote(k)).append(": ").append(quote(v)).append(",\n");
    }

    static String quote(String s) {
        StringBuilder b = new StringBuilder("\"");
        for (char c : s.toCharArray()) {
            switch (c) {
                case '"' -> b.append("\\\"");
                case '\\' -> b.append("\\\\");
                case '\n' -> b.append("\\n");
                case '\r' -> b.append("\\r");
                case '\t' -> b.append("\\t");
                case '\b' -> b.append("\\b");
                case '\f' -> b.append("\\f");
                default -> {
                    if (c < 0x20) b.append(String.format("\\u%04x", (int) c));
                    else b.append(c);
                }
            }
        }
        return b.append('"').toString();
    }

    // ------------------------------------------------------------------ gravacao

    /** Nome do arquivo do pacote: {@code <nome>-<versao>.zip}. */
    public static String fileName(PackagePlan plan) {
        return plan.name() + "-" + plan.version() + ".zip";
    }

    /** O destino ja existe (a interface pede consentimento antes de substituir). */
    public static boolean exists(Path outDir, PackagePlan plan) {
        return Files.exists(outDir.resolve(fileName(plan)), LinkOption.NOFOLLOW_LINKS);
    }

    public static Built build(ImportedProject p, PackagePlan plan, Path outDir, boolean overwrite, SafeZip.Cancel cancel) throws ImportProblem {
        Preview pv = preview(p, plan);
        return write(p, pv, outDir, overwrite, cancel);
    }

    static Built write(ImportedProject p, Preview pv, Path outDir, boolean overwrite, SafeZip.Cancel cancel) throws ImportProblem {
        if (cancel.requested()) throw new ImportProblem(cancelled(p));
        if (!unchanged(p, pv, true)) throw new ImportProblem(changed(p));
        if (outDir == null || !Files.isDirectory(outDir)) throw new ImportProblem(Code.WRITE_FAILED);
        return writeChecked(p, pv, outDir.resolve(fileName(pv.plan())).toAbsolutePath().normalize(), overwrite, cancel);
    }

    /**
     * Grava o pacote no ARQUIVO {@code target} escolhido pela pessoa (o nome e dela). As mesmas garantias de {@link #build}:
     * temporario ao lado do destino, conferencia pelo validador real antes da troca, e nada com o nome final em caso de
     * falha ou cancelamento. Um arquivo existente so e substituido com {@code overwrite}.
     */
    public static Built writeTo(ImportedProject p, Preview pv, Path target, boolean overwrite, SafeZip.Cancel cancel) throws ImportProblem {
        if (cancel.requested()) throw new ImportProblem(cancelled(p));
        if (!unchanged(p, pv, true)) throw new ImportProblem(changed(p));
        Path file = target == null ? null : target.toAbsolutePath().normalize();
        if (file == null || file.getParent() == null || !Files.isDirectory(file.getParent())) throw new ImportProblem(Code.WRITE_FAILED);
        return writeChecked(p, pv, file, overwrite, cancel);
    }

    private static Code cancelled(ImportedProject p) {
        return p.fromFolder() ? Code.FOLDER_CANCELLED : Code.CANCELLED;
    }

    private static Code changed(ImportedProject p) {
        return p.fromFolder() ? Code.FOLDER_CHANGED : Code.SOURCE_CHANGED;
    }

    /**
     * A origem continua como foi lida? ZIP: tamanho e data do arquivo. Pasta: cada arquivo INCLUIDO, por tamanho e data e,
     * com {@code content}, pelo conteudo (um arquivo da pasta que nao entra no pacote pode mudar a vontade).
     */
    private static boolean unchanged(ImportedProject p, Preview pv, boolean content) {
        if (!p.fromFolder()) return ProjectImporter.sourceUnchanged(p);
        // os arquivos de fora da pasta (extraFiles) nao sao da pasta: quem os escolheu confere se mudaram
        Set<String> ofFolder = new HashSet<>(pv.files().keySet());
        ofFolder.removeAll(pv.plan().extraFiles().keySet());
        return ProjectImporter.folderUnchanged(p, ofFolder, content);
    }

    private static Built writeChecked(ImportedProject p, Preview pv, Path target, boolean overwrite, SafeZip.Cancel cancel) throws ImportProblem {
        Path outDir = target.getParent();
        String fileName = String.valueOf(target.getFileName());
        Code exists = p.fromFolder() ? Code.DESTINATION_EXISTS : Code.TARGET_EXISTS;
        try {
            if (Files.exists(target, LinkOption.NOFOLLOW_LINKS) && Files.isSameFile(target, p.source())) throw new ImportProblem(Code.SAME_AS_SOURCE);
        } catch (IOException e) {
            throw Io.target(e, outDir);
        }
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS) && !overwrite) throw new ImportProblem(exists, fileName);
        Path tmp;
        try {
            tmp = Files.createTempFile(outDir, "." + fileName + ".", ".parcial");
        } catch (IOException e) {
            throw Io.target(e, outDir);
        }
        boolean moved = false;
        try {
            zip(p, pv, tmp, cancel);
            if (Files.size(tmp) > ZipLimits.DEFAULT.zipBytes()) throw new ImportProblem(Code.PACKAGE_LIMIT);
            verify(p, pv, tmp);
            beforeMove.run();
            if (cancel.requested()) throw new ImportProblem(cancelled(p));
            if (!unchanged(p, pv, false)) throw new ImportProblem(changed(p));
            try {
                if (overwrite) {
                    try {
                        Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                    } catch (AtomicMoveNotSupportedException e) {
                        Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING); // so com o consentimento de substituir
                    }
                } else {
                    Files.move(tmp, target); // sem substituir: se alguem criou o arquivo agora, falha
                }
            } catch (FileAlreadyExistsException e) {
                throw new ImportProblem(exists, fileName);
            }
            moved = true;
            String sha = sha256(target);
            return new Built(target, pv.fingerprint(), sha, pv.contentIdentity(), pv.plan().name(), pv.plan().version(), pv.plan().entry(), pv.files().size(),
                    Files.size(target));
        } catch (IOException e) {
            throw Io.target(e, outDir);
        } finally {
            if (!moved) {
                try {
                    Files.deleteIfExists(tmp);
                } catch (IOException ignored) {
                    // o temporario tem nome de temporario: nunca passa por pacote pronto
                }
            }
        }
    }

    /** ZIP deterministico: descritor primeiro, depois os arquivos em ordem; data fixa; Deflate nivel 9. */
    private static void zip(ImportedProject p, Preview pv, Path tmp, SafeZip.Cancel cancel) throws IOException, ImportProblem {
        long fixed = LocalDateTime.of(1980, 1, 1, 0, 0).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli();
        try (OutputStream raw = opener.open(tmp); ZipOutputStream z = new ZipOutputStream(new BufferedOutputStream(raw), StandardCharsets.UTF_8)) {
            z.setLevel(Deflater.BEST_COMPRESSION);
            put(z, ExecutionPackage.EXTERNAL_DESCRIPTOR, pv.descriptor(), fixed);
            for (Map.Entry<String, String> e : pv.files().entrySet()) {
                if (cancel.requested()) throw new ImportProblem(cancelled(p));
                byte[] data = pv.plan().extraFiles().get(e.getKey());
                if (data == null) {
                    Path f = p.root().resolve(e.getKey()).normalize();
                    if (!f.startsWith(p.root())) throw new ImportProblem(Code.VERIFY_FAILED);
                    data = Files.readAllBytes(f);
                }
                // os bytes empacotados sao os conferidos na importacao (a pasta da operacao nao muda entre uma coisa e outra)
                if (!e.getValue().equals(ExecutionPackage.fileHash(data))) throw new ImportProblem(Code.VERIFY_FAILED);
                put(z, e.getKey(), data, fixed);
            }
        }
        try (FileChannel ch = FileChannel.open(tmp, StandardOpenOption.WRITE)) {
            ch.force(true);
        }
    }

    private static void put(ZipOutputStream z, String name, byte[] data, long time) throws IOException {
        ZipEntry e = new ZipEntry(name);
        e.setTime(time);
        e.setMethod(ZipEntry.DEFLATED);
        z.putNextEntry(e);
        z.write(data);
        z.closeEntry();
    }

    /** O arquivo gravado, lido de novo pelo leitor seguro e conferido pelo validador do Agent: mesma impressao, mesma entrada. */
    private static void verify(ImportedProject p, Preview pv, Path tmp) throws ImportProblem {
        Path dir = null;
        try {
            dir = Files.createTempDirectory(p.workDir(), "verificacao-");
            SafeZip.extract(tmp, dir, ZipLimits.DEFAULT, SafeZip.Cancel.NEVER);
            ExecutionPackage pk = ExecutionPackage.inspect(dir);
            if (!pk.fingerprint().equals(pv.fingerprint()) || !pk.entry().equals(pv.plan().entry())
                    || !pv.plan().version().equals(pk.packageVersion())) {
                throw new ImportProblem(Code.VERIFY_FAILED);
            }
        } catch (ExecRefused e) {
            throw new ImportProblem(Code.VERIFY_FAILED, e.code().code());
        } catch (ImportProblem e) {
            throw e.code() == Code.NO_SPACE ? e : new ImportProblem(Code.VERIFY_FAILED, e.code().code());
        } catch (IOException e) {
            throw Io.work(e, p.workDir());
        } finally {
            Io.deleteTree(dir);
        }
    }

    static String sha256(Path f) throws IOException {
        var md = ProjectImporter.sha256();
        try (InputStream in = Files.newInputStream(f)) {
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) md.update(buf, 0, n);
        }
        return HexFormat.of().formatHex(md.digest());
    }
}
