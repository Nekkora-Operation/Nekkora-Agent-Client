package com.nekkora.client.ui;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import com.nekkora.client.remote.RemoteMachine.Activity;

/**
 * AGENT-CLIENT-001 - a orientacao da ocupacao incerta e a mesma no aplicativo e na Platform. Ela nao promete liberar: sair da conta
 * do Windows ou reiniciar PODE permitir uma nova confirmacao, e a maquina continua indisponivel ate haver evidencia suficiente.
 */
class RemoteUncertainTextTest {

    private static final String GUIDANCE = "Não foi possível confirmar que a execução terminou. A máquina permanece indisponível para novas "
            + "execuções. Sair da conta do Windows ou reiniciar este computador e abrir o aplicativo novamente pode permitir uma nova "
            + "confirmação. Se a situação persistir, entre em contato com o suporte.";

    @Test
    void aOrientacaoEOTextoCombinado() {
        assertEquals(GUIDANCE, RemoteText.UNCERTAIN_GUIDANCE);
    }

    @Test
    void asDuasOcupacoesIncertasTrazemAOrientacaoSemPrometerLiberacao() {
        for (Activity a : new Activity[] {Activity.REMOTE_UNCERTAIN, Activity.LOCAL_UNCERTAIN}) {
            String text = RemoteText.activity(a);
            assertTrue(text.startsWith("Ocupação incerta: "), text);
            assertTrue(text.contains(GUIDANCE), text);
            assertFalse(text.contains("encerra essa dúvida"), text);
        }
        // a origem continua dita: a da Platform nao muda o resultado; a local nao vai a Platform
        assertTrue(RemoteText.activity(Activity.REMOTE_UNCERTAIN).contains("solicitada pela Platform"));
        assertTrue(RemoteText.activity(Activity.REMOTE_UNCERTAIN).endsWith("O resultado da automação não muda."));
        assertTrue(RemoteText.activity(Activity.LOCAL_UNCERTAIN).contains("iniciada neste computador"));
        assertTrue(RemoteText.activity(Activity.LOCAL_UNCERTAIN).contains("nada dela é enviado à Platform"));
    }
}
