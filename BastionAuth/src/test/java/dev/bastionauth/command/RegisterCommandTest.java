package dev.bastionauth.command;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.ParseResults;
import net.minecraft.server.command.ServerCommandSource;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

class RegisterCommandTest {

    @Test
    void registerAndRegAcceptOneOrTwoArguments() {
        CommandDispatcher<ServerCommandSource> dispatcher = new CommandDispatcher<>();
        dispatcher.register(AuthCommands.buildRegister("register"));
        dispatcher.register(AuthCommands.buildRegister("reg"));

        for (String cmd : new String[]{
                "register Pass1234",
                "reg Pass1234",
                "register Pass1234 Pass1234",
                "reg Pass1234 Pass1234",
                "reg Pass1234 Other123"
        }) {
            ParseResults<ServerCommandSource> parsed = dispatcher.parse(cmd, null);
            assertNotNull(parsed.getContext().getCommand(), "Command should parse as executable: " + cmd);
            assertFalse(parsed.getReader().canRead(), "No trailing unparsed text expected for: " + cmd);
        }

        // Bare /reg or /register without password is still incomplete
        ParseResults<ServerCommandSource> bare = dispatcher.parse("reg", null);
        assertNull(bare.getContext().getCommand());
    }
}
