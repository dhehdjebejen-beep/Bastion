package dev.bastionclaims.command;

import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.tree.CommandNode;
import net.minecraft.server.command.ServerCommandSource;

final class CommandAliases {
    private CommandAliases() {}

    static void add(CommandNode<ServerCommandSource> parent, String original, String alias) {
        var target = parent.getChild(original);
        var copy = LiteralArgumentBuilder.<ServerCommandSource>literal(alias).requires(target.getRequirement());
        if (target.getCommand() != null) copy.executes(target.getCommand());
        target.getChildren().forEach(copy::then);
        parent.addChild(copy.build());
    }
}
