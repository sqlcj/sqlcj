package org.sqlcj.languageserver;

import org.eclipse.lsp4j.jsonrpc.Launcher;
import org.eclipse.lsp4j.launch.LSPLauncher;
import org.eclipse.lsp4j.services.LanguageClient;

import java.io.PrintStream;
import java.util.concurrent.ExecutionException;

/**
 * Starts the language server over standard input and output. Arguments are
 * ignored, because some clients name the transport in one.
 */
public final class Main {

    private Main() {
    }

    public static void main(String[] args) throws InterruptedException {
        PrintStream protocol = System.out;

        // Standard output belongs to the protocol, so whatever else prints must not
        // reach it.
        System.setOut(System.err);

        SqlcjLanguageServer server = new SqlcjLanguageServer();
        Launcher<LanguageClient> launcher = LSPLauncher.createServerLauncher(server, System.in, protocol);

        server.connect(launcher.getRemoteProxy());

        try {
            launcher.startListening().get();
        } catch (ExecutionException e) {
            e.printStackTrace();
        }

        // The input has ended, and the server must not outlive its editor.
        server.exit();
    }
}
