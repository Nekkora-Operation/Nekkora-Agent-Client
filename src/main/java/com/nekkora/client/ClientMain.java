package com.nekkora.client;

import java.io.IOException;
import java.util.Optional;

import javax.swing.JOptionPane;
import javax.swing.SwingUtilities;

import com.formdev.flatlaf.FlatLaf;
import com.nekkora.client.auth.BrowserSignIn;
import com.nekkora.client.auth.DefaultBrowser;
import com.nekkora.client.auth.PlatformApi;
import com.nekkora.client.auth.PlatformOrigin;
import com.nekkora.client.pack.Workshop;
import com.nekkora.client.signin.SignInFlow;
import com.nekkora.client.storage.ClientDataDir;
import com.nekkora.client.storage.ClientPreferences;
import com.nekkora.client.storage.InstanceLock;
import com.nekkora.client.ui.ClientWindow;
import com.nekkora.client.ui.SignInText;
import com.nekkora.client.ui.Themes;

/**
 * Entrada do Nekkora Agent (Client). Abre uma janela, com a tela de entrada. Nao inicia tarefas, automacoes nem o
 * Nekkora Agent; nao le o perfil dele. Do disco, so a propria pasta de dados. Se ESTE computador ja foi habilitado para
 * execucao remota (ato explicito, com codigo da Platform e confirmacao aqui), a presenca da maquina e enviada enquanto o
 * aplicativo estiver aberto; sem essa habilitacao, nada e enviado antes de a pessoa entrar.
 */
public final class ClientMain {

    private ClientMain() {
    }

    public static void main(String[] args) {
        ClientDataDir data = ClientDataDir.resolve();
        Optional<InstanceLock> lock;
        try {
            data.create();
            lock = InstanceLock.acquire(data.lockFile());
        } catch (IOException e) {
            lock = Optional.empty();
        }
        ClientPreferences preferences = new ClientPreferences(data.preferencesFile());
        Optional<InstanceLock> held = lock;
        SwingUtilities.invokeLater(() -> {
            FlatLaf.setUseNativeWindowDecorations(true);
            Themes.apply(preferences.theme());
            if (held.isEmpty()) {
                JOptionPane.showMessageDialog(null, SignInText.ALREADY_RUNNING, SignInText.APP_NAME, JOptionPane.INFORMATION_MESSAGE);
                System.exit(0);
                return;
            }
            PlatformOrigin origin;
            try {
                origin = PlatformOrigin.resolve();
            } catch (IllegalStateException e) {
                // endereco da Platform fora do permitido: o aplicativo nao abre apontando para outro lugar
                JOptionPane.showMessageDialog(null, SignInText.BAD_CONFIGURATION, SignInText.APP_NAME, JOptionPane.ERROR_MESSAGE);
                System.exit(2);
                return;
            }
            BrowserSignIn signIn = new BrowserSignIn(origin, new PlatformApi(origin), new DefaultBrowser(), BrowserSignIn.Timing.DEFAULT);
            SignInFlow flow = new SignInFlow(signIn, SwingUtilities::invokeLater);
            // area local de pacotes, na pasta de dados DESTE aplicativo (nunca a do Nekkora Agent administrativo)
            Workshop workshop = new Workshop(data.root());
            // execucao local: so deste computador, sem vinculo de maquina com a Platform
            com.nekkora.client.run.Runner runner = new com.nekkora.client.run.Runner(data.root(), workshop.packages(), java.awt.GraphicsEnvironment::isHeadless);
            // as execucoes pedidas pela Platform ficam em pastas proprias, dentro da pasta do vinculo da maquina
            runner.enableManaged(data.remoteDir());
            runner.reconcile();
            java.util.concurrent.ExecutorService background = java.util.concurrent.Executors.newFixedThreadPool(2, r -> {
                Thread t = new Thread(r, "consultas");
                t.setDaemon(true);
                return t;
            });
            // execucao remota: o vinculo DA MAQUINA com a Platform, separado da entrada da pessoa. Sem um vinculo guardado,
            // nada e enviado; habilitar exige um codigo criado na Platform e a confirmacao neste computador
            com.nekkora.client.remote.RemoteMachine remote = new com.nekkora.client.remote.RemoteMachine(
                    new com.nekkora.client.remote.MachineVault(data.remoteDir(), new com.nekkora.client.remote.WindowsKeyring()),
                    new com.nekkora.client.remote.MachineChannel(origin), BuildInfo.load().version());
            ClientWindow window = new ClientWindow(flow, preferences::saveTheme, () -> {
                // fechar: a execucao local em andamento (a pessoa ja confirmou) e encerrada e registrada como cancelada;
                // a tentativa em curso e cancelada e a sessao encerrada na Platform; nada fica para a proxima abertura
                runner.close();
                // AGENT-CLIENT-001: a tentativa remota que estava em execucao tem o desfecho (cancelada) informado a Platform ja,
                // com prazo curto; sem rede ou sem tempo, fica no diario e a proxima abertura informa
                remote.reportClosing(java.time.Duration.ofSeconds(8));
                // fechar o aplicativo NAO desabilita a maquina: so a presenca para
                remote.close();
                flow.close();
                signIn.close();
                held.get().close();
                System.exit(0);
            }, BuildInfo.load(), background, workshop, runner);
            window.setPlatformOrigin(String.valueOf(origin.api()));
            // inventario de Python: a descoberta e a da execucao local (limitada, com prazo); a camada remota so recebe a
            // identidade local, o tipo e a versao, e manda a Platform um identificador opaco - nunca o caminho
            remote.setPythonFinder(() -> runner.installedPythons().stream()
                    .map(p -> new com.nekkora.client.remote.RemoteMachine.PythonSeen(p.id(), p.virtual(), p.version())).toList());
            // execucao do que a Platform solicitar: o canal da maquina recebe e baixa; quem confere e executa e o motor, numa
            // execucao gerenciada (mesma vaga da local, registro proprio, sem as aprovacoes locais). So esta ponte ve os dois
            // AMBIENTE-PYTHON-001: o ambiente gerenciado por execucao (venv temporario a partir de uma instalacao deste computador; o
            // Python da maquina nunca recebe nada). Indice: o PyPI publico; o de laboratorio so com a API deste computador
            com.nekkora.client.env.ManagedEnvironments environments = new com.nekkora.client.env.ManagedEnvironments(data.remoteDir(),
                    com.nekkora.client.env.ManagedEnvironments.index(origin.apiOnThisComputer(),
                            System.getProperty(com.nekkora.client.env.ManagedEnvironments.LAB_INDEX_PROPERTY)),
                    preferences::managedCacheMiB);
            remote.setWork(new RemoteWork(runner, environments, preferences::saveManagedCacheMiB));

            // a vaga do computador mudou (execucao local ou da Platform): a tela e a disponibilidade informada sao atualizadas ja
            runner.onOccupancy(remote::occupancyChanged);
            // sobra de uma queda entre o desfecho e a limpeza: o codigo de tentativas antigas sai; pasta de saida nunca
            remote.sweep();
            window.setRemote(remote);
            remote.start();
            // "Abrir pasta do arquivo" depois de gerar um pacote: so pede ao sistema que mostre a pasta
            window.setReveal(path -> workshop.folderUri(path).ifPresent(uri -> com.nekkora.client.auth.FolderOpener.open(java.net.URI.create(uri))));
            // "Abrir pasta" na preparacao da execucao (pacote de origem, copia executada, saida): idem; nada da pasta e executado
            window.setOpenFolder(folder -> runner.outputTextFile(folder).map(com.nekkora.client.auth.FolderOpener::openText).orElse(false)
                    || runner.folderUri(folder).map(uri -> com.nekkora.client.auth.FolderOpener.open(java.net.URI.create(uri))).orElse(false));
            Runtime.getRuntime().addShutdownHook(new Thread(flow::close, "encerramento"));
            window.setVisible(true);
        });
    }
}
