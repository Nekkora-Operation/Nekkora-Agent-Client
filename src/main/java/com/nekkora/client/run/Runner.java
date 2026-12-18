package com.nekkora.client.run;

import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.time.Clock;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import com.nekkora.client.pack.AtomicWriter;
import com.nekkora.client.pack.ExecRefused;
import com.nekkora.client.pack.ExecutionPackage;
import com.nekkora.client.pack.LocalPackages;
import com.nekkora.client.pack.PackageContext;

/**
 * A execucao local, como a tela a usa: recebe caminhos como texto, devolve resumos e, quando algo e recusado, UMA frase
 * em portugues ({@link Refused}). Por baixo, o executor de sempre ({@link RunController}).
 * <p>
 * E SOMENTE LOCAL. Este aplicativo nao tem vinculo de maquina com a Platform: nada daqui registra execucao la, envia
 * eventos ou registros de monitoramento, aceita gatilho remoto ou entra em fila de envio. O pacote {@code run} nao fala
 * com a rede. Cada execucao guarda, desde o inicio e sem poder mudar, o contexto (organizacao, ambiente, pacote) em que
 * nasceu; nada a reatribui depois.
 * <p>
 * Nada comeca sozinho: {@link #start} exige o pacote guardado e integro, a aprovacao explicita daquele conteudo exato,
 * um Python escolhido pela pessoa e compativel (as dependencias sao conferidas, NUNCA instaladas) e uma pasta de saida.
 * As chamadas bloqueiam (disco e processos): a tela as faz fora da fila de eventos.
 */
public final class Runner implements AutoCloseable {

    /** Recusa de uma etapa, com a frase para a pessoa (inclui o codigo de suporte). */
    public static final class Refused extends Exception {
        private static final long serialVersionUID = 1L;

        public Refused(String message) {
            super(message, null, false, false);
        }
    }

    /**
     * O pacote conferido na area local: o que vai ser executado e se aquele conteudo ja foi aprovado. {@code packageDir}: a
     * pasta, gerenciada pelo aplicativo, em que o pacote conferido esta guardado - e a ORIGEM da execucao. O processo nao
     * roda nela: ao iniciar, o executor cria uma copia conferida propria daquela execucao ({@link Status#runDir()}), que
     * antes do inicio ainda nao existe. {@code declaredName}: o nome que o pacote declara.
     */
    public record Checked(String fingerprint, String shortFingerprint, String name, String packageVersion, String entry, String pythonRequirement,
                          List<String> dependencies, boolean approved, String packageDir, String declaredName) {
    }

    /** O interpretador conferido contra o pacote: versao encontrada; compativel e com as dependencias exatas instaladas. */
    public record Python(String path, String version) {
    }

    /**
     * Retrato de uma execucao (a ativa ou a ultima). {@code organizationId} e {@code workspaceId} sao os do INICIO.
     * {@code detail}: por que terminou assim, quando ha o que dizer. {@code outputFolder}: onde o script gravou.
     * {@code outputText}: o arquivo, neste computador, com o que o processo escreveu na saida padrao e na saida de erro
     * (vazio se a execucao nao chegou a lancar o processo).
     */
    public record Status(String id, UUID organizationId, UUID workspaceId, String fingerprint, String name, boolean running, boolean finished,
                         boolean succeeded, String state, String detail, long elapsedMillis, String outputFolder, boolean cancelRequested, String runDir,
                         String outputText) {
        /**
         * {@code runDir}: a pasta de onde o processo Python desta execucao roda (a copia conferida do pacote, criada no
         * inicio); vazio se a execucao foi recusada antes de a copia existir.
         */
        public Status {
            runDir = runDir == null ? "" : runDir;
            outputText = outputText == null ? "" : outputText;
        }
    }

    /**
     * Um ambiente Python que a pessoa pode escolher, com a situacao CONTRA o pacote conferido. {@code id}: identidade do
     * ambiente (preserva a escolha entre buscas). {@code folderName}: {@code .venv}/{@code venv} no ambiente do projeto.
     * {@code version}: vazio quando nao foi possivel verificar. {@code pending}: os requisitos declarados nao atendidos,
     * cada um com o que foi encontrado.
     */
    public record PythonOption(String id, PythonEnvironments.Kind kind, String folderName, String path, String version, PythonEnvironments.State state,
                               List<String> pending) {
        public boolean usable() {
            return state == PythonEnvironments.State.COMPATIBLE;
        }
    }

    /**
     * As instalacoes encontradas neste computador. {@code requirement}: a faixa de Python que o pacote declara.
     * {@code failedSources}: fontes que nao responderam (busca parcial). {@code unanswered}: candidatos que nao
     * responderam como Python e por isso nao sao opcao.
     */
    public record PythonList(List<PythonOption> options, String requirement, List<String> failedSources, int unanswered, boolean cancelled) {
    }

    /** Os ambientes da pasta indicada. {@code problems}: o que nao virou ambiente ({@code nome} + motivo). */
    public record ProjectPythons(String folder, List<PythonOption> options, List<PythonEnvironments.Problem> problems, boolean cancelled) {
    }

    /** Por que uma execucao gerenciada nao comecou, em termos que quem a pediu entende. */
    public enum ManagedRefusal {
        /** Ja ha uma execucao em andamento neste computador (de qualquer tipo). */
        BUSY,
        /** O ZIP nao confere (SHA-256 ou impressao), nao e um pacote valido, ou mudou. */
        PACKAGE_INVALID,
        /** O pacote e de um tipo que este aplicativo nao executa (so pacote Python externo). */
        PACKAGE_UNSUPPORTED,
        /** O Python indicado nao existe mais neste computador, ou nao responde. */
        ENVIRONMENT_GONE,
        /** O Python indicado nao atende a versao que o pacote exige. */
        ENVIRONMENT_INCOMPATIBLE,
        /** Falta, no Python indicado, alguma dependencia (do pacote ou das indicadas por quem pediu), na versao exata. */
        DEPENDENCIES_MISSING,
        /** Nao ha sessao interativa utilizavel (tela bloqueada, sessao de servico, sem area de trabalho). */
        SESSION_UNAVAILABLE,
        /** Este computador nao conseguiu preparar as pastas ou gravar o registro. */
        STORAGE
    }

    public static final class ManagedRefused extends Exception {
        private static final long serialVersionUID = 1L;
        private final ManagedRefusal why;

        public ManagedRefused(ManagedRefusal why) {
            super(why.name(), null, false, false);
            this.why = why;
        }

        public ManagedRefusal why() {
            return why;
        }
    }

    /**
     * O que uma execucao gerenciada e AGORA. {@code state}: RUNNING, SUCCEEDED, FAILED, CANCELLED, TIMED_OUT ou UNKNOWN (terminou
     * sem que o fim fosse observado, ou nao ha registro). {@code exitCode}: so quando o processo terminou e o codigo foi lido.
     */
    public record ManagedStatus(String id, String state, Integer exitCode) {
        public boolean running() {
            return "RUNNING".equals(state);
        }
    }

    /**
     * O que quem pede uma execucao gerenciada entrega. {@code dir}: a pasta dela, de {@link #managedDir}. {@code environmentPython}
     * (AMBIENTE-PYTHON-001): o interpretador do ambiente preparado PARA ESTA tentativa, dentro de {@code dir/ambiente}; nulo no modo de
     * sempre, em que o Python escolhido ({@code pythonId}) e usado como esta.
     */
    public record ManagedJob(UUID organizationId, UUID workspaceId, UUID automationId, UUID automationVersionId, Path zip, String sha256, String fingerprint,
                             List<String> dependencies, String pythonId, Path dir, Path environmentPython) {

        public ManagedJob(UUID organizationId, UUID workspaceId, UUID automationId, UUID automationVersionId, Path zip, String sha256, String fingerprint,
                          List<String> dependencies, String pythonId, Path dir) {
            this(organizationId, workspaceId, automationId, automationVersionId, zip, sha256, fingerprint, dependencies, pythonId, dir, null);
        }

        /** O mesmo, com o ambiente preparado ({@code environmentPython} nulo ou vazio: o modo de sempre). */
        public static ManagedJob of(UUID organizationId, UUID workspaceId, UUID automationId, UUID automationVersionId, String zip, String sha256,
                                    String fingerprint, List<String> dependencies, String pythonId, String dir, String environmentPython) {
            return new ManagedJob(organizationId, workspaceId, automationId, automationVersionId, Path.of(zip), sha256, fingerprint, dependencies, pythonId,
                    Path.of(dir), environmentPython == null || environmentPython.isEmpty() ? null : Path.of(environmentPython));
        }

        /** O mesmo, com os caminhos em texto (para quem monta o aplicativo, que nao toca em disco). */
        public static ManagedJob of(UUID organizationId, UUID workspaceId, UUID automationId, UUID automationVersionId, String zip, String sha256,
                                    String fingerprint, List<String> dependencies, String pythonId, String dir) {
            return new ManagedJob(organizationId, workspaceId, automationId, automationVersionId, Path.of(zip), sha256, fingerprint, dependencies, pythonId,
                    Path.of(dir));
        }
    }

    private volatile Path managedRoot;
    private final LocalPackages packages;
    private final RunController controller;
    private final PythonEnvironments environments;
    private final java.util.Map<String, PythonEnvironments.Environment> known = new java.util.concurrent.ConcurrentHashMap<>();
    private final List<Consumer<Status>> listeners = new CopyOnWriteArrayList<>();
    private volatile String lastOutputRoot;

    /**
     * @param dataRoot a pasta de dados do Client (nunca a do Nekkora Agent administrativo)
     * @param headless se nao ha area de trabalho (a sessao interativa e exigida para executar)
     */
    public Runner(Path dataRoot, LocalPackages packages, BooleanSupplier headless) {
        this(packages, new RunController(new RunStore(dataRoot.resolve("execucoes"), AtomicWriter.DEFAULT),
                new ApprovalLedger(ApprovalLedger.defaultFile(dataRoot), AtomicWriter.DEFAULT),
                SessionProbe.system(System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("win"), System.getenv(), headless),
                Clock.systemUTC(), dataRoot));
    }

    public Runner(LocalPackages packages, RunController controller) {
        this(packages, controller, new PythonEnvironments(PythonSources.system(controller.probeDir()), controller.probeDir()));
    }

    public Runner(LocalPackages packages, RunController controller, PythonEnvironments environments) {
        this.packages = packages;
        this.controller = controller;
        this.environments = environments;
        controller.addListener(s -> {
            // a tela da execucao local so acompanha o que a pessoa iniciou aqui
            if (controller.managed(s.record().id())) return;
            Status status = status(s);
            listeners.forEach(l -> l.accept(status));
        });
    }

    // ------------------------------------------------------------------------------- execucao gerenciada

    /**
     * Liga as execucoes gerenciadas (PLATFORM-CLIENT-EXECUCAO-REMOTA-001, T03): as que nao nascem de uma aprovacao da pessoa
     * neste aplicativo. {@code root} e uma pasta dentro da pasta de dados; os registros ficam em {@code root/execucoes} e o
     * trabalho de cada uma em {@code root/tentativas/<id>}. Chamado uma vez, antes de {@link #reconcile}.
     */
    public void enableManaged(Path root) {
        Path base = root.toAbsolutePath().normalize();
        controller.enableManaged(RunStore.managed(base.resolve("execucoes"), AtomicWriter.DEFAULT), base.resolve("tentativas"));
        managedRoot = base.resolve("tentativas");
    }

    /** A pasta de trabalho de uma execucao gerenciada ({@code key}: um UUID de quem pede). Nao a cria. Vazio: fora do formato ou desligado. */
    public Optional<Path> managedDir(String key) {
        Path root = managedRoot;
        if (root == null || key == null || !key.matches("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")) return Optional.empty();
        return Optional.of(root.resolve(key));
    }

    /** O caminho de {@link #managedDir}, em texto. */
    public Optional<String> managedFolder(String key) {
        // reserva de espaco: com o disco perto do fim nenhum trabalho novo e aceito - antes de esgotar, e sem apagar nada do que
        // esta guardado (resultados sem confirmacao, pastas de execucoes com processos sem prova de encerramento)
        if (managedFree.getAsLong() < managedReserveBytes) return Optional.empty();
        return managedDir(key).map(Path::toString);
    }

    /** Quanto espaco livre tem de sobrar no disco das execucoes da Platform para um trabalho novo ser aceito. */
    public static final long MANAGED_RESERVE_BYTES = 1024L * 1024 * 1024;
    private volatile long managedReserveBytes = MANAGED_RESERVE_BYTES;
    private volatile java.util.function.LongSupplier managedFree = () -> {
        Path root = managedRoot;
        try {
            Path at = root;
            while (at != null && !Files.exists(at)) at = at.getParent();
            return at == null ? Long.MAX_VALUE : Files.getFileStore(at).getUsableSpace();
        } catch (java.io.IOException | RuntimeException e) {
            return Long.MAX_VALUE;
        }
    };

    /** So para teste: de onde vem o espaco livre e qual a reserva. */
    public void managedSpace(java.util.function.LongSupplier free, long reserveBytes) {
        this.managedFree = free;
        this.managedReserveBytes = reserveBytes;
    }

    /** O espaco livre esta abaixo da reserva: nenhum trabalho novo da Platform e aceito ate haver espaco. */
    public boolean managedSpaceLow() {
        return managedFree.getAsLong() < managedReserveBytes;
    }

    /**
     * As pastas de tentativa MANTIDAS porque os processos da execucao delas nao tem prova de encerramento: quantas sao e quanto
     * ocupam. Nada delas e apagado automaticamente.
     */
    public long[] managedProtected() {
        long[] n = new long[2];
        Path root = managedRoot;
        if (root == null || !Files.isDirectory(root, java.nio.file.LinkOption.NOFOLLOW_LINKS)) return n;
        try (java.nio.file.DirectoryStream<Path> ds = Files.newDirectoryStream(root)) {
            for (Path dir : ds) {
                String key = String.valueOf(dir.getFileName());
                if (managedDir(key).isEmpty() || !inUse(key)) continue;
                n[0]++;
                try (java.util.stream.Stream<Path> walk = Files.walk(dir, 20)) {
                    for (Path p : walk.limit(50_000).toList()) {
                        if (Files.isRegularFile(p, java.nio.file.LinkOption.NOFOLLOW_LINKS)) n[1] += Files.size(p);
                    }
                }
            }
        } catch (java.io.IOException | RuntimeException e) {
            // o que ja foi contado vale
        }
        return n;
    }

    /** Avisa quando a ocupacao do computador muda (inicio, fim, finalizando, incerta, liberada). So o aviso: sem conteudo nenhum. */
    public void onOccupancy(Runnable listener) {
        controller.onOccupancy(listener);
    }

    /** Por que o computador esta ocupado por execucao LOCAL: {@code RUNNING}, {@code FINISHING}, {@code UNCERTAIN} ou vazio. */
    public String localHold() {
        return controller.hold(true);
    }

    /** {@code true} se ha uma execucao em andamento neste computador, local ou gerenciada. */
    public boolean busy() {
        return controller.occupied();
    }

    /**
     * Confere o pacote, o Python e as dependencias e INICIA uma execucao gerenciada. Em ordem: nada em andamento; ZIP
     * conferido (SHA-256 e impressao) e extraido em {@code dir/pacote}; o Python indicado ainda existe; as dependencias
     * indicadas por quem pede estao nele, na versao exata; e entao as travas do motor (pacote reconferido, sessao, versao do
     * Python e dependencias do pacote, saida em {@code dir/saida}). As aprovacoes locais nao sao consultadas nem criadas. Nada
     * e instalado. Devolve o identificador da execucao. Bloqueia (processos, com prazo): fora da linha de eventos.
     */
    public String startManaged(ManagedJob job) throws ManagedRefused {
        return startManaged(job, null);
    }

    /**
     * O interpretador do ambiente gerenciado da tentativa: so vale o que esta em {@code dir/ambiente} (a pasta preparada para ESTA
     * tentativa), arquivo comum, sem ligacao no caminho. Qualquer outra coisa: o ambiente nao esta mais aqui.
     */
    private static Path preparedPython(ManagedJob job) throws ManagedRefused {
        try {
            Path env = job.dir().toAbsolutePath().normalize().resolve("ambiente");
            Path p = job.environmentPython().toAbsolutePath().normalize();
            if (!p.startsWith(env) || !Files.isRegularFile(p, java.nio.file.LinkOption.NOFOLLOW_LINKS) || !p.toRealPath().startsWith(env.toRealPath())) {
                throw new ManagedRefused(ManagedRefusal.ENVIRONMENT_GONE);
            }
            return p;
        } catch (java.io.IOException | RuntimeException e) {
            throw new ManagedRefused(ManagedRefusal.ENVIRONMENT_GONE);
        }
    }

    /**
     * AMBIENTE-PYTHON-001: quem diz se a pasta de ambiente de uma tentativa esta EM PREPARO agora (nao pode ser apagada). Sem quem
     * diga, nenhuma esta.
     */
    private volatile java.util.function.Predicate<Path> environmentBusy = p -> false;

    public void setEnvironmentBusy(java.util.function.Predicate<Path> busy) {
        environmentBusy = busy == null ? p -> false : busy;
    }

    /**
     * AMBIENTE-PYTHON-001: quem encerra, antes de apagar a pasta de uma tentativa, o {@code venv}/{@code pip} que tenha sobrado de
     * uma queda do aplicativo (a camada {@code env}, que lancou e marcou esses processos). Sem quem faca, nada.
     */
    private volatile java.util.function.Consumer<Path> environmentLeftovers = p -> {
    };

    public void setEnvironmentLeftovers(java.util.function.Consumer<Path> stop) {
        environmentLeftovers = stop == null ? p -> {
        } : stop;
    }

    /** O executavel de uma instalacao de {@link #installedPythons}, pelo identificador dela, se ainda existe. */
    public Optional<Path> installedPython(String id) {
        return installedPath(id);
    }

    /** O mesmo, entregando a saida do processo, linha a linha, a {@code output} (nulo: lida e desprezada). */
    public String startManaged(ManagedJob job, OutputLines.Sink output) throws ManagedRefused {
        if (managedRoot == null || job.dir() == null || !job.dir().toAbsolutePath().normalize().startsWith(managedRoot)) {
            throw new ManagedRefused(ManagedRefusal.STORAGE);
        }
        if (controller.isRunning()) throw new ManagedRefused(ManagedRefusal.BUSY);
        ExecutionPackage pkg;
        try {
            pkg = com.nekkora.client.pack.DownloadedPackages.unpackVerified(job.zip(), job.sha256(), job.fingerprint(), job.dir().resolve("pacote"),
                    () -> false);
        } catch (com.nekkora.client.pack.ImportProblem e) {
            throw new ManagedRefused(e.detail().filter(com.nekkora.client.pack.ErrorCode.EXEC_PACKAGE_UNSUPPORTED.code()::equals).isPresent() ? ManagedRefusal.PACKAGE_UNSUPPORTED
                    : e.code() == com.nekkora.client.pack.ImportProblem.Code.DOWNLOAD_STORE_FAILED ? ManagedRefusal.STORAGE : ManagedRefusal.PACKAGE_INVALID);
        }
        Path python = job.environmentPython() == null ? installedPath(job.pythonId()).orElseThrow(() -> new ManagedRefused(ManagedRefusal.ENVIRONMENT_GONE))
                : preparedPython(job);
        // a lista efetiva e conferida no interpretador que vai executar (no ambiente preparado, de novo, depois da conferencia do preparo)
        requireListed(python, job.dependencies());
        try {
            Path out = Files.createDirectories(job.dir().resolve("saida"));
            RunContext run = new RunContext(job.organizationId(), job.workspaceId(), pkg.fingerprint(), pkg.name(), job.automationId(),
                    job.automationVersionId());
            return controller.startManaged(new RunController.Request(pkg.dir(), run, python, out, null), output).record().id().value();
        } catch (ExecRefused e) {
            throw new ManagedRefused(switch (e.code()) {
                case EXEC_ALREADY_RUNNING, EXEC_PROCESSES_PENDING -> ManagedRefusal.BUSY;
                case EXEC_SESSION_UNAVAILABLE, EXEC_SESSION_LOCKED, EXEC_UNSUPPORTED_OS -> ManagedRefusal.SESSION_UNAVAILABLE;
                case EXEC_PYTHON_INVALID -> ManagedRefusal.ENVIRONMENT_GONE;
                case EXT_ENVIRONMENT_INCOMPATIBLE -> ManagedRefusal.ENVIRONMENT_INCOMPATIBLE;
                case EXEC_OUTPUT_INVALID, EXEC_STORAGE_FAILED, EXEC_LAUNCH_FAILED -> ManagedRefusal.STORAGE;
                default -> ManagedRefusal.PACKAGE_INVALID;
            });
        } catch (java.io.IOException | IllegalArgumentException e) {
            throw new ManagedRefused(ManagedRefusal.STORAGE);
        }
    }

    /** O estado de uma execucao gerenciada, pelo identificador de {@link #startManaged}. Vazio: nao e (ou nao e mais) conhecida. */
    public Optional<ManagedStatus> managedStatus(String id) {
        if (!ExecutionId.valid(id)) return Optional.empty();
        ExecutionId eid = new ExecutionId(id);
        if (!controller.managed(eid)) return Optional.empty();
        Optional<RunController.Snapshot> active = controller.running().filter(s -> s.record().id().equals(eid));
        if (active.isPresent()) return Optional.of(new ManagedStatus(id, "RUNNING", null));
        return controller.record(eid).map(r -> new ManagedStatus(id, switch (r.state()) {
            case READY, STARTING, RUNNING -> "RUNNING";
            case SUCCEEDED -> "SUCCEEDED";
            case FAILED -> "FAILED";
            case CANCELLED -> "CANCELLED";
            case TIMED_OUT -> "TIMED_OUT";
            case BLOCKED, OUTCOME_UNKNOWN -> "UNKNOWN";
        }, r.exitCode()));
    }

    /**
     * Este computador CONFERIU que nada da execucao gerenciada continua em andamento nele: nem o processo lancado, nem os
     * descendentes vistos durante o acompanhamento? Falso tambem quando nao ha como saber (fim nao visto, posse incerta).
     */
    public boolean managedProcessGone(String id) {
        return "GONE".equals(managedProcesses(id));
    }

    /**
     * O que este computador sabe dos processos de uma execucao gerenciada: {@code GONE} (ha prova de que nenhum continua),
     * {@code ALIVE} (em andamento, ou o processo principal terminou e ha descendentes vivos) ou {@code UNCERTAIN}.
     */
    public String managedProcesses(String id) {
        if (!ExecutionId.valid(id)) return "UNCERTAIN";
        ExecutionId eid = new ExecutionId(id);
        return controller.managed(eid) ? controller.processTree(eid).name() : "UNCERTAIN";
    }

    /** Pede o cancelamento de uma execucao gerenciada em andamento. {@code false}: nao esta em andamento. */
    public boolean cancelManaged(String id) {
        if (!ExecutionId.valid(id)) return false;
        ExecutionId eid = new ExecutionId(id);
        if (!controller.managed(eid)) return false;
        RunController.CancelResult r = controller.cancel(eid, ExecutionRecord.CancelSource.MANAGED_REQUEST);
        return r == RunController.CancelResult.REQUESTED || r == RunController.CancelResult.ALREADY_REQUESTED;
    }

    /** Um arquivo que uma execucao gerenciada gravou na pasta de saida: o nome relativo a ela (com {@code /}), o caminho e o tamanho. */
    public record ManagedOutput(String name, String file, long size) {
    }

    /**
     * O que a execucao gerenciada gravou na pasta de saida DELA, em ordem estavel (pelo nome relativo). So arquivos comuns
     * dentro da pasta: ligacoes nao sao seguidas nem listadas, e nada fora da pasta e alcancado. O arquivo de sinal do
     * aplicativo fica de fora. No maximo 10.000 entradas sao percorridas.
     */
    public List<ManagedOutput> managedOutputs(String key, String id) {
        Path dir = managedDir(key).orElse(null);
        if (dir == null || !ExecutionId.valid(id)) return List.of();
        Path out = dir.resolve("saida").resolve(id);
        if (!Files.isDirectory(out, java.nio.file.LinkOption.NOFOLLOW_LINKS)) return List.of();
        List<ManagedOutput> found = new java.util.ArrayList<>();
        try (java.util.stream.Stream<Path> walk = Files.walk(out, 16)) {
            for (Path p : walk.limit(10_000).toList()) {
                if (!Files.isRegularFile(p, java.nio.file.LinkOption.NOFOLLOW_LINKS)) continue;
                String name = out.relativize(p).toString().replace('\\', '/');
                if (name.equals(ExternalSignal.SIGNAL_FILE)) continue;
                found.add(new ManagedOutput(name, p.toString(), Files.size(p)));
            }
        } catch (java.io.IOException | RuntimeException e) {
            // o que ja foi lido vale; o resto fica de fora
        }
        found.sort(java.util.Comparator.comparing(ManagedOutput::name));
        return List.copyOf(found);
    }

    /** Apaga o CODIGO de uma execucao gerenciada (o ZIP e a copia extraida). O que a automacao gravou na saida fica. */
    public void discardManaged(String key) {
        discardManaged(key, null);
    }

    /**
     * Ha processo da execucao gerenciada desta pasta que ainda pode estar vivo? Nada dela e apagado enquanto isso: arquivo em
     * uso por processo nao se apaga. Vale para as execucoes que tem o registro dos processos ({@link ProcessTree#FILE}); as de
     * versoes anteriores do aplicativo, sem ele, seguem a regra antiga.
     */
    private boolean inUse(String key) {
        Optional<Path> dir = managedDir(key);
        if (dir.isEmpty()) return false;
        Path out = dir.get().resolve("saida");
        if (!Files.isDirectory(out, java.nio.file.LinkOption.NOFOLLOW_LINKS)) return false;
        try (java.nio.file.DirectoryStream<Path> ds = Files.newDirectoryStream(out)) {
            for (Path p : ds) {
                String id = String.valueOf(p.getFileName());
                if (!ExecutionId.valid(id)) continue;
                ExecutionId eid = new ExecutionId(id);
                if (!controller.managed(eid) || !controller.tracked(eid)) continue;
                if (controller.processTree(eid) != ProcessTree.Verdict.GONE) return true;
            }
        } catch (java.io.IOException | RuntimeException e) {
            return true;
        }
        return false;
    }

    /**
     * O mesmo, e tambem a copia que foi EXECUTADA ({@code id}: a execucao, terminada). O registro da execucao fica. O ambiente
     * gerenciado da tentativa ({@code ambiente}) sai junto - nunca com processo vivo, nunca durante o preparo, e sem seguir ligacoes.
     */
    public void discardManaged(String key, String id) {
        if (inUse(key)) return;
        managedDir(key).ifPresent(dir -> {
            try {
                Files.deleteIfExists(dir.resolve("pacote.zip"));
            } catch (java.io.IOException e) {
                // tentado de novo na proxima vez
            }
            RunStore.deleteTree(dir.resolve("pacote"));
            discardEnvironment(dir);
            removeIfEmpty(dir);
        });
        if (id != null && ExecutionId.valid(id)) controller.discardManagedCopy(new ExecutionId(id));
    }

    /** Apaga o que a execucao gerenciada gravou na pasta de saida (quem chama ja tem a confirmacao de que tudo foi recebido). */
    public void discardManagedOutputs(String key) {
        if (inUse(key)) return;
        managedDir(key).ifPresent(dir -> {
            RunStore.deleteTree(dir.resolve("saida"));
            try {
                Files.deleteIfExists(dir.resolve(HELD_MARK));
            } catch (java.io.IOException e) {
                // fica para a proxima limpeza
            }
            removeIfEmpty(dir);
        });
    }

    /**
     * Por quanto tempo uma pasta de saida sem confirmacao de recebimento fica neste computador antes de ser removida, quando
     * ninguem disse outro prazo ({@link #setManagedKeep}).
     */
    public static final java.time.Duration MANAGED_OUTPUT_RETENTION = java.time.Duration.ofDays(7);

    private volatile java.time.Duration managedKeep = MANAGED_OUTPUT_RETENTION;

    /** O prazo de guarda vigente (de 1 a 90 dias; fora disso, fica o que estava). Quem conduz a execucao gerenciada o informa. */
    public void setManagedKeep(java.time.Duration keep) {
        if (keep != null && keep.toDays() >= 1 && keep.toDays() <= 90) {
            managedKeep = keep;
        }
    }

    private static final String HELD_MARK = "pendente.txt";
    private volatile Clock managedClock = Clock.systemUTC();

    /** O relogio do prazo de guarda (para testes). */
    public void setManagedClock(Clock clock) {
        managedClock = clock;
    }

    /** Uma pasta de saida guardada sem confirmacao de recebimento. {@code removeAt}: a partir de quando a limpeza a remove. */
    public record ManagedHeld(String key, String reason, String dir, int files, long bytes, long sinceEpochSecond, long removeAtEpochSecond) {
    }

    /**
     * Marca a pasta de saida de {@code key} como pendente, com o motivo: ela fica neste computador ate o prazo de guarda vencer.
     * O prazo conta da PRIMEIRA marca: marcar de novo so troca o motivo (a pasta que estava sendo enviada passa a ter um
     * impedimento, por exemplo), nunca a data. Pasta de saida sem arquivo nenhum nao e pendencia: sai.
     */
    public void holdManagedOutputs(String key, String reason) {
        managedDir(key).ifPresent(dir -> {
            if (count(dir.resolve("saida"))[0] == 0) {
                discardManagedOutputs(key);
                return;
            }
            String[] m = mark(dir, reason);
            if (reason != null && reason.matches("[A-Z_]{1,40}") && !reason.equals(m[1])) {
                try {
                    Files.writeString(dir.resolve(HELD_MARK), m[0] + "\n" + reason + "\n", java.nio.charset.StandardCharsets.UTF_8);
                } catch (java.io.IOException | RuntimeException e) {
                    // fica o motivo anterior; a data nao muda
                }
            }
        });
    }

    /** As pastas de saida guardadas (fora a de {@code exceptKey}). Uma sobra sem marca e marcada agora: o prazo dela comeca aqui. */
    public List<ManagedHeld> heldManaged(String exceptKey) {
        Path root = managedRoot;
        if (root == null || !Files.isDirectory(root, java.nio.file.LinkOption.NOFOLLOW_LINKS)) return List.of();
        List<ManagedHeld> found = new java.util.ArrayList<>();
        try (java.nio.file.DirectoryStream<Path> ds = Files.newDirectoryStream(root)) {
            for (Path dir : ds) {
                String key = String.valueOf(dir.getFileName());
                if (key.equals(exceptKey) || managedDir(key).isEmpty() || !Files.isDirectory(dir, java.nio.file.LinkOption.NOFOLLOW_LINKS)) continue;
                long[] n = count(dir.resolve("saida"));
                if (n[0] == 0) continue;
                String[] m = mark(dir, "NOT_CONFIRMED");
                long since = Long.parseLong(m[0]);
                found.add(new ManagedHeld(key, m[1], dir.resolve("saida").toString(), (int) n[0], n[1], since, since + managedKeep.toSeconds()));
            }
        } catch (java.io.IOException | RuntimeException e) {
            // o que ja foi lido vale
        }
        found.sort(java.util.Comparator.comparing(ManagedHeld::sinceEpochSecond).thenComparing(ManagedHeld::key));
        return List.copyOf(found);
    }

    /** Le a marca de pendencia de {@code dir} (inicio em segundos, motivo); se nao ha uma legivel, grava agora com {@code reason}. */
    private String[] mark(Path dir, String reason) {
        Path file = dir.resolve(HELD_MARK);
        try {
            List<String> lines = Files.readAllLines(file, java.nio.charset.StandardCharsets.UTF_8);
            if (lines.size() >= 2 && lines.get(0).matches("[0-9]{1,12}") && lines.get(1).matches("[A-Z_]{1,40}")) {
                return new String[] {lines.get(0), lines.get(1)};
            }
        } catch (java.io.IOException | RuntimeException e) {
            // sem marca legivel: grava
        }
        String why = reason != null && reason.matches("[A-Z_]{1,40}") ? reason : "NOT_CONFIRMED";
        String since = String.valueOf(managedClock.instant().getEpochSecond());
        try {
            Files.writeString(file, since + "\n" + why + "\n", java.nio.charset.StandardCharsets.UTF_8);
        } catch (java.io.IOException | RuntimeException e) {
            // sem conseguir gravar, o prazo recomeca na proxima leitura: a pasta fica mais tempo, nunca menos
        }
        return new String[] {since, why};
    }

    /** Quantos arquivos comuns ha em {@code out} e quantos bytes somam. Ligacoes nao sao seguidas. */
    private static long[] count(Path out) {
        long[] n = new long[2];
        if (!Files.isDirectory(out, java.nio.file.LinkOption.NOFOLLOW_LINKS)) return n;
        try (java.util.stream.Stream<Path> walk = Files.walk(out, 17)) {
            for (Path p : walk.limit(10_000).toList()) {
                if (!Files.isRegularFile(p, java.nio.file.LinkOption.NOFOLLOW_LINKS) || String.valueOf(p.getFileName()).equals(ExternalSignal.SIGNAL_FILE)) continue;
                n[0]++;
                n[1] += Files.size(p);
            }
        } catch (java.io.IOException | RuntimeException e) {
            // o que ja foi contado vale
        }
        return n;
    }

    /**
     * Apaga o CODIGO (ZIP e copia extraida) das pastas de execucoes gerenciadas que nao sao a de {@code keepKey} - sobra de uma
     * queda entre o desfecho e a limpeza. Com uma execucao em andamento, nao faz nada. Uma pasta de saida so e apagada depois de
     * o prazo de guarda vigente, contado da marca de pendencia dela (a sobra sem marca e marcada agora). So mexe em
     * pastas de tentativa (nome no formato) dentro da pasta das execucoes gerenciadas. Devolve quantas pastas foram limpas.
     */
    public int sweepManaged(String keepKey) {
        Path root = managedRoot;
        if (root == null || controller.occupied() || !Files.isDirectory(root, java.nio.file.LinkOption.NOFOLLOW_LINKS)) return 0;
        int n = 0;
        try (java.nio.file.DirectoryStream<Path> ds = Files.newDirectoryStream(root)) {
            for (Path dir : ds) {
                String key = String.valueOf(dir.getFileName());
                if (key.equals(keepKey) || managedDir(key).isEmpty() || !Files.isDirectory(dir, java.nio.file.LinkOption.NOFOLLOW_LINKS)) continue;
                boolean code = Files.exists(dir.resolve("pacote.zip"), java.nio.file.LinkOption.NOFOLLOW_LINKS)
                        || Files.exists(dir.resolve("pacote"), java.nio.file.LinkOption.NOFOLLOW_LINKS)
                        || Files.exists(dir.resolve("ambiente"), java.nio.file.LinkOption.NOFOLLOW_LINKS)
                        // AMBIENTE-PYTHON-001: so a pasta de trabalho do preparo (um registro do pip que estava preso quando o ambiente saiu)
                        || Files.exists(dir.resolve("preparo"), java.nio.file.LinkOption.NOFOLLOW_LINKS);

                if (code) {
                    discardManaged(key, null);
                    n++;
                }
                // resultado sem confirmacao de recebimento: fica ate o prazo de guarda vencer, contado da marca de pendencia
                if (count(dir.resolve("saida"))[0] > 0) {
                    long since = Long.parseLong(mark(dir, "NOT_CONFIRMED")[0]);
                    if (managedClock.instant().getEpochSecond() >= since + managedKeep.toSeconds()) {
                        discardManagedOutputs(key);
                        if (!code) n++;
                    }
                } else if (Files.isDirectory(dir, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                    discardManagedOutputs(key);
                }
            }
        } catch (java.io.IOException | RuntimeException e) {
            // fica para a proxima abertura
        }
        return n;
    }

    /** O ambiente gerenciado da tentativa e a pasta de trabalho do preparo, se nao estao em preparo agora. Sem seguir ligacoes. */
    private void discardEnvironment(Path dir) {
        Path env = dir.resolve("ambiente");
        if (!Files.exists(env, java.nio.file.LinkOption.NOFOLLOW_LINKS) && !Files.exists(dir.resolve("preparo"), java.nio.file.LinkOption.NOFOLLOW_LINKS)) return;
        try {
            if (environmentBusy.test(env.toAbsolutePath().normalize())) return;
            environmentLeftovers.accept(dir);
        } catch (RuntimeException e) {
            return;
        }
        SafeTree.delete(dir.resolve("preparo"));
        SafeTree.delete(env);
    }

    private static void removeIfEmpty(Path dir) {
        try (java.util.stream.Stream<Path> s = Files.list(dir)) {
            if (s.findAny().isEmpty()) Files.deleteIfExists(dir);
        } catch (java.io.IOException | RuntimeException e) {
            // pasta com conteudo, ou ja removida
        }
    }

    /** O executavel de uma instalacao de {@link #installedPythons}, pelo identificador dela, se ainda existe. */
    private static Optional<Path> installedPath(String id) {
        String prefix = "computador:";
        if (id == null || !id.startsWith(prefix) || id.length() == prefix.length()) return Optional.empty();
        try {
            Path p = Path.of(id.substring(prefix.length()));
            return p.isAbsolute() && Files.isRegularFile(p) ? Optional.of(p) : Optional.empty();
        } catch (java.nio.file.InvalidPathException e) {
            return Optional.empty();
        }
    }

    /** As dependencias indicadas por quem pede ({@code nome==versao}) estao no Python, na versao exata. Nada e instalado. */
    private void requireListed(Path python, List<String> dependencies) throws ManagedRefused {
        ManagedCheck c = listed(python, dependencies);
        switch (c.outcome()) {
            case SATISFIED -> {
            }
            case MISSING, NOT_VERIFIED -> throw new ManagedRefused(ManagedRefusal.DEPENDENCIES_MISSING);
            case ENVIRONMENT_GONE -> throw new ManagedRefused(ManagedRefusal.ENVIRONMENT_GONE);
        }
    }

    /** O resultado de {@link #verifyManaged}. */
    public enum ManagedCheckOutcome {
        SATISFIED, MISSING, ENVIRONMENT_GONE, NOT_VERIFIED
    }

    /** {@code missing}: os itens PEDIDOS que nao estao no Python na versao exata (ou que nao estao no formato {@code nome==versao}). */
    public record ManagedCheck(ManagedCheckOutcome outcome, List<String> missing) {
    }

    /**
     * A conferencia sob demanda (plano 5.9): as dependencias estao no Python de {@code pythonId} (uma instalacao de
     * {@link #installedPythons}), na versao exata? E a MESMA conferencia feita antes de iniciar uma execucao gerenciada, sem
     * iniciar nada. Nada e instalado, nenhum ambiente e criado, e o resultado diz so o que falta do que foi perguntado.
     */
    public ManagedCheck verifyManaged(String pythonId, List<String> dependencies) {
        Path python = installedPath(pythonId).orElse(null);
        if (python == null) return new ManagedCheck(ManagedCheckOutcome.ENVIRONMENT_GONE, List.of());
        return listed(python, dependencies);
    }

    private ManagedCheck listed(Path python, List<String> dependencies) {
        java.util.Map<String, String> wanted = new java.util.LinkedHashMap<>();
        java.util.Map<String, String> asked = new java.util.LinkedHashMap<>();
        List<String> missing = new java.util.ArrayList<>();
        for (String d : dependencies == null ? List.<String>of() : dependencies) {
            if (!ExecutionPackage.validDependency(d)) {
                // fora do formato nao ha como conferir: conta como ausente (a execucao seria recusada do mesmo jeito)
                missing.add(d);
                continue;
            }
            int at = d.indexOf("==");
            String name = d.substring(0, at);
            int extras = name.indexOf('[');
            String key = ExecutionPackage.normalized(extras < 0 ? name : name.substring(0, extras));
            wanted.put(key, d.substring(at + 2).strip());
            asked.put(key, d);
        }
        if (wanted.isEmpty()) return new ManagedCheck(missing.isEmpty() ? ManagedCheckOutcome.SATISFIED : ManagedCheckOutcome.MISSING, List.copyOf(missing));
        PythonProbe.Info info;
        try {
            info = PythonProbe.run(python, List.copyOf(wanted.keySet()), controller.probeDir(), PythonProbe.DEFAULT_TIMEOUT, PythonProbe.Cancel.NEVER);
        } catch (PythonProbe.Failed | RuntimeException e) {
            // o Python nao respondeu: sem conferencia. Antes de iniciar uma execucao isto e tratado como ambiente ausente
            return new ManagedCheck(Files.isRegularFile(python) ? ManagedCheckOutcome.NOT_VERIFIED : ManagedCheckOutcome.ENVIRONMENT_GONE, List.of());
        }
        if (info.installed() == null) return new ManagedCheck(ManagedCheckOutcome.NOT_VERIFIED, List.of());
        for (java.util.Map.Entry<String, String> w : wanted.entrySet()) {
            String found = info.installed().get(w.getKey());
            if (found == null || !found.strip().equals(w.getValue())) missing.add(asked.get(w.getKey()));
        }
        return new ManagedCheck(missing.isEmpty() ? ManagedCheckOutcome.SATISFIED : ManagedCheckOutcome.MISSING, List.copyOf(missing));
    }

    /** Uma vez, ao abrir o aplicativo: fecha os registros de execucoes que ficaram abertas de uma sessao anterior. */
    public void reconcile() {
        controller.reconcile();
    }

    /** Avisos de andamento, numa thread do executor (a tela repassa para a fila de eventos). */
    public void addListener(Consumer<Status> listener) {
        listeners.add(listener);
    }

    public void removeListener(Consumer<Status> listener) {
        listeners.remove(listener);
    }

    /** Confere de novo o pacote guardado (arquivo por arquivo) no contexto pedido. De outro contexto, nao existe. */
    public Checked check(UUID organization, UUID workspace, String fingerprint) throws Refused {
        try {
            PackageContext context = new PackageContext(organization, workspace);
            LocalPackages.Item item = packages.find(context, fingerprint).orElseThrow(() -> new Refused("Este pacote não está neste computador, neste ambiente. Abra Editar e escolha o pacote desta máquina."));
            ExecutionPackage pkg = packages.inspect(context, fingerprint);
            return new Checked(pkg.fingerprint(), pkg.shortFingerprint(), item.displayName(), item.packageVersion(), item.entry(), item.pythonRequirement(),
                    item.dependencies(), controller.approvals().approved(pkg), pkg.dir().toString(), item.declaredName());
        } catch (ExecRefused e) {
            throw new Refused(e.code().message());
        } catch (IllegalArgumentException e) {
            throw new Refused("Este pacote não está neste computador, neste ambiente. Abra Editar e escolha o pacote desta máquina.");
        }
    }

    /**
     * Confere o interpretador escolhido pela pessoa contra o pacote: e um Python de verdade, de versao que o pacote
     * aceita, com as dependencias exatas ja instaladas. Nada e instalado nem alterado no ambiente dela.
     */
    public Python python(UUID organization, UUID workspace, String fingerprint, String pythonPath) throws Refused {
        try {
            ExecutionPackage pkg = packages.inspect(new PackageContext(organization, workspace), fingerprint);
            PythonRuntime.Probe probe = PythonRuntime.probe(PythonRuntime.validate(path(pythonPath, "Escolha o interpretador Python.")), controller.probeDir());
            PythonRuntime.requireCompatible(probe, pkg);
            PythonRuntime.requireDependencies(probe.python(), pkg);
            return new Python(probe.python().toString(), probe.pythonVersion());
        } catch (ExecRefused e) {
            throw new Refused(e.code().message());
        }
    }

    /**
     * As instalacoes de Python deste computador, cada uma conferida contra o pacote (versao e dependencias declaradas).
     * Descoberta LIMITADA as fontes do sistema; nada e instalado nem alterado. Bloqueia: fora da linha de eventos.
     */
    /** As instalacoes de Python deste computador (so identidade local, tipo e versao), sem conferir pacote nenhum. */
    public List<PythonEnvironments.Installed> installedPythons() {
        return environments.installed(PythonProbe.Cancel.NEVER);
    }

    public PythonList pythons(UUID organization, UUID workspace, String fingerprint, PythonProbe.Cancel cancel) throws Refused {
        ExecutionPackage pkg = inspected(organization, workspace, fingerprint);
        PythonEnvironments.Discovery d = environments.discover(pkg, cancel);
        return new PythonList(remember(d.environments()), pkg.pythonRequirement(), d.failedSources(), d.unanswered(), d.cancelled());
    }

    /**
     * O ambiente virtual cuja RAIZ e a pasta que a pessoa escolheu (com o nome que tiver), conferido contra o pacote. A
     * pasta do codigo e a pasta de saida nao mudam com isto. Nada e procurado em subpastas nem em outras pastas; nada e
     * criado. Sem ambiente na resposta, {@code problems} diz por que - e nada do que ja estava escolhido muda.
     */
    public ProjectPythons virtualEnvironment(UUID organization, UUID workspace, String fingerprint, String folder, PythonProbe.Cancel cancel) throws Refused {
        ExecutionPackage pkg = inspected(organization, workspace, fingerprint);
        Path dir = path(folder, "Selecione a pasta do ambiente virtual.");
        PythonEnvironments.Project p = environments.virtual(dir, pkg, cancel);
        return new ProjectPythons(String.valueOf(p.folder()), remember(p.environments()), p.problems(), p.cancelled());
    }

    /**
     * Confere de novo UM ambiente ja listado contra o pacote como ele esta AGORA. Se o interpretador sumiu ou nao
     * responde, volta "nao foi possivel verificar": nenhum outro ambiente e posto no lugar. Vazio: cancelado.
     */
    public Optional<PythonOption> recheckPython(UUID organization, UUID workspace, String fingerprint, String id, PythonProbe.Cancel cancel) throws Refused {
        ExecutionPackage pkg = inspected(organization, workspace, fingerprint);
        PythonEnvironments.Environment before = known.get(id);
        if (before == null) {
            throw new Refused("Este ambiente Python não está mais na lista. Use Buscar novamente.");
        }
        PythonEnvironments.Environment now = environments.recheck(before, pkg, cancel);
        if (now == null) {
            return Optional.empty();
        }
        known.put(now.id(), now);
        return Optional.of(option(now));
    }

    private ExecutionPackage inspected(UUID organization, UUID workspace, String fingerprint) throws Refused {
        try {
            return packages.inspect(new PackageContext(organization, workspace), fingerprint);
        } catch (ExecRefused e) {
            throw new Refused(e.code().message());
        } catch (IllegalArgumentException e) {
            throw new Refused("Este pacote não está neste computador, neste ambiente. Abra Editar e escolha o pacote desta máquina.");
        }
    }

    private List<PythonOption> remember(List<PythonEnvironments.Environment> list) {
        List<PythonOption> out = new java.util.ArrayList<>();
        for (PythonEnvironments.Environment e : list) {
            known.put(e.id(), e);
            out.add(option(e));
        }
        return List.copyOf(out);
    }

    private static PythonOption option(PythonEnvironments.Environment e) {
        List<String> pending = new java.util.ArrayList<>();
        for (PythonEnvironments.Pending p : e.pending()) {
            pending.add(p.requirement() + (p.installed() == null ? " (não instalado)" : " (instalada a versão " + p.installed() + ")"));
        }
        return new PythonOption(e.id(), e.kind(), e.folderName(), e.python().toString(), e.version() == null ? "" : e.version(), e.state(), List.copyOf(pending));
    }

    /**
     * O endereco {@code file:} de uma PASTA que existe, para a tela pedir ao sistema que a mostre no gerenciador de arquivos.
     * Abrir a pasta nao executa nada dela. Vazio se o caminho nao e uma pasta.
     */
    public Optional<String> folderUri(String folder) {
        try {
            Path p = folder == null || folder.isBlank() ? null : Path.of(folder.trim()).toAbsolutePath();
            if (p != null && localOutputText(p)) return Optional.of(p.toUri().toString());
            return p != null && Files.isDirectory(p) ? Optional.of(p.toUri().toString()) : Optional.empty();
        } catch (InvalidPathException | SecurityException e) {
            return Optional.empty();
        }
    }

    /**
     * O caminho do arquivo com a saida do processo de uma execucao iniciada aqui, conferido: e o UNICO arquivo que o aplicativo
     * pede ao sistema para abrir, no programa padrao de texto. Qualquer outro caminho (pasta, outro arquivo): vazio. Pedir ao
     * sistema para "navegar" ate o arquivo o abriria no navegador padrao; abrir outro tipo de arquivo poderia executa-lo.
     */
    public Optional<String> outputTextFile(String file) {
        try {
            Path p = file == null || file.isBlank() ? null : Path.of(file.trim()).toAbsolutePath();
            return p != null && localOutputText(p) ? Optional.of(p.normalize().toString()) : Optional.empty();
        } catch (InvalidPathException | SecurityException e) {
            return Optional.empty();
        }
    }

    /**
     * {@code true} so para o arquivo de texto com a saida do processo de uma execucao iniciada aqui: um arquivo comum, com o
     * nome fixo, dentro da pasta de um registro local. E o unico ARQUIVO que o aplicativo pede ao sistema para abrir.
     */
    private boolean localOutputText(Path p) {
        Path root = controller.store().root().toAbsolutePath().normalize();
        Path n = p.normalize();
        return RunController.OUTPUT_TEXT.equals(String.valueOf(n.getFileName())) && n.getParent() != null && root.equals(n.getParent().getParent())
                && Files.isRegularFile(n, java.nio.file.LinkOption.NOFOLLOW_LINKS);
    }

    /** A pasta de saida precisa existir (a execucao cria nela uma subpasta propria). */
    public String output(String folder) throws Refused {
        Path p = path(folder, "Escolha a pasta de saída.");
        if (!Files.isDirectory(p)) {
            throw new Refused("A pasta de saída não existe. Escolha uma pasta existente.");
        }
        return p.toString();
    }

    /**
     * Aprovacao EXPLICITA da pessoa para ESTE conteudo exato (a impressao digital conferida agora). Aprovar nao inicia
     * nada. Qualquer mudanca nos arquivos muda a impressao digital e exige nova aprovacao.
     */
    public void approve(UUID organization, UUID workspace, String fingerprint) throws Refused {
        try {
            controller.approvals().approve(packages.inspect(new PackageContext(organization, workspace), fingerprint), Clock.systemUTC().instant());
        } catch (ExecRefused e) {
            throw new Refused(e.code().message());
        }
    }

    /**
     * Inicia a execucao local. O contexto (organizacao, ambiente, pacote e, se houver, a automacao e a versao da Platform
     * a que a linha correspondia) e gravado no registro e nao muda mais.
     */
    public Status start(UUID organization, UUID workspace, String fingerprint, UUID automationId, UUID automationVersionId, String pythonPath,
                        String outputFolder) throws Refused {
        try {
            PackageContext context = new PackageContext(organization, workspace);
            LocalPackages.Item item = packages.find(context, fingerprint).orElseThrow(() -> new Refused("Este pacote não está neste computador, neste ambiente. Abra Editar e escolha o pacote desta máquina."));
            RunContext run = new RunContext(organization, workspace, item.fingerprint(), item.displayName(), automationId, automationVersionId);
            Path out = Path.of(output(outputFolder));
            lastOutputRoot = out.toString();
            return status(controller.start(new RunController.Request(item.dir(), run, path(pythonPath, "Escolha o interpretador Python."), out, null)));
        } catch (ExecRefused e) {
            throw new Refused(e.code().message());
        }
    }

    /**
     * A execucao em andamento, se houver, de QUALQUER tipo (a gerenciada tambem ocupa o computador): e o que as salvaguardas
     * de sair, terminar sessao e trocar de contexto consultam.
     */
    public Optional<Status> running() {
        return controller.running().map(this::status);
    }

    /** AGENT-CLIENT-001: a execucao em andamento, se houver, e gerenciada (nao iniciada pela pessoa aqui)? A janela usa isso para o texto dos avisos. */
    public boolean runningManaged() {
        return controller.running().filter(s -> controller.managed(s.record().id())).isPresent();
    }

    /** A execucao ativa ou a ultima desta sessao do aplicativo. */
    public Optional<Status> current() {
        return controller.current().filter(s -> !controller.managed(s.record().id())).map(this::status);
    }

    /** Pede o cancelamento da execucao em andamento (o processo e os que ele abriu). Nao bloqueia. */
    public boolean cancel() {
        // o botao da tela local so cancela o que a pessoa iniciou aqui; a gerenciada e cancelada por quem a pediu
        if (controller.running().filter(s -> controller.managed(s.record().id())).isPresent()) return false;
        return controller.cancel();
    }

    /**
     * Encerramento do aplicativo: cancela a execucao em andamento (registrada como cancelada pelo encerramento), espera
     * ate 15 s e grava os registros. O que o script ja fez no sistema nao e desfeito.
     */
    @Override
    public void close() {
        controller.close();
    }

    private Status status(RunController.Snapshot s) {
        ExecutionRecord r = s.record();
        boolean finished = r.state().terminal();
        String detail = r.code() == null ? "" : r.code().message();
        if (r.cancellation() != null && !finished) {
            detail = "Cancelamento pedido; aguardando o processo terminar.";
        }
        String out = lastOutputRoot == null ? "" : Path.of(lastOutputRoot).resolve(r.id().value()).toString();
        return new Status(r.id().value(), r.context().organizationId(), r.context().workspaceId(), r.context().fingerprint(), r.context().localName(), s.running(),
                finished, r.state() == ExecutionState.SUCCEEDED, r.state().label(), detail, s.elapsedMillis(), out, r.cancellation() != null,
                controller.runCopy(r.id()).map(Path::toString).orElse(""), controller.outputText(r.id()).map(Path::toString).orElse(""));
    }

    private static Path path(String text, String whenMissing) throws Refused {
        if (text == null || text.isBlank()) {
            throw new Refused(whenMissing);
        }
        try {
            return Path.of(text.trim());
        } catch (InvalidPathException e) {
            throw new Refused(whenMissing);
        }
    }
}
