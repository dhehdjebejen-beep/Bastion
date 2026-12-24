package dev.bastionauth.command;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import dev.bastionauth.BastionAuth;
import dev.bastionauth.core.AuthManager;
import dev.bastionauth.core.Lang;
import net.minecraft.server.command.CommandManager;
import net.minecraft.server.command.ServerCommandSource;

import static com.mojang.brigadier.arguments.StringArgumentType.getString;
import static com.mojang.brigadier.arguments.StringArgumentType.word;
import static net.minecraft.server.command.CommandManager.argument;
import static net.minecraft.server.command.CommandManager.literal;

/**
 * Player commands: /register /reg, /login /l, /logout,
 * /changepassword /changepw and the /auth admin tree.
 *
 * <p>Passwords are plain {@code word()} arguments and must not contain spaces
 * (also enforced by the password policy). Vanilla does not log a
 * successfully-parsed player command, but it DOES echo the full raw text of a
 * command that fails to parse ("Unknown or incomplete command"). The command
 * gate ({@code CommandManagerMixin}) therefore cancels malformed auth commands
 * from unauthenticated players before that log line can be written.
 */
public final class AuthCommands {

    public static void register(CommandDispatcher<ServerCommandSource> dispatcher) {
        dispatcher.register(buildRegister("register"));
        dispatcher.register(buildRegister("reg"));
        dispatcher.register(buildLogin("login"));
        dispatcher.register(buildLogin("l"));
        dispatcher.register(buildChangePassword("changepassword"));
        dispatcher.register(buildChangePassword("changepw"));
        dispatcher.register(literal("logout").executes(ctx -> {
            AuthManager m = BastionAuth.manager();
            if (m == null) return 0;
            m.logout(ctx.getSource().getPlayerOrThrow());
            return 1;
        }));
        dispatcher.register(buildCaptcha("капча"));
        dispatcher.register(buildCaptcha("captcha"));
        dispatcher.register(adminTree());
        TwoFactorCommands.register(dispatcher);
        LinkCommands.register(dispatcher);
    }

    static LiteralArgumentBuilder<ServerCommandSource> buildRegister(String name) {
        return LiteralArgumentBuilder.<ServerCommandSource>literal(name)
                .then(com.mojang.brigadier.builder.RequiredArgumentBuilder.<ServerCommandSource, String>argument(Lang.arg("пароль"), word())
                        .executes(ctx -> {
                            AuthManager m = BastionAuth.manager();
                            if (m == null) return 0;
                            m.tryRegister(ctx.getSource().getPlayerOrThrow(),
                                    getString(ctx, Lang.arg("пароль")));
                            return 1;
                        })
                        .then(com.mojang.brigadier.builder.RequiredArgumentBuilder.<ServerCommandSource, String>argument(Lang.arg("повтор"), word())
                                .executes(ctx -> {
                                    AuthManager m = BastionAuth.manager();
                                    if (m == null) return 0;
                                    m.tryRegister(ctx.getSource().getPlayerOrThrow(),
                                            getString(ctx, Lang.arg("пароль")), getString(ctx, Lang.arg("повтор")));
                                    return 1;
                                })));
    }

    private static LiteralArgumentBuilder<ServerCommandSource> buildLogin(String name) {
        return literal(name)
                .then(argument(Lang.arg("пароль"), word())
                        .executes(ctx -> {
                            AuthManager m = BastionAuth.manager();
                            if (m == null) return 0;
                            m.tryLogin(ctx.getSource().getPlayerOrThrow(), getString(ctx, Lang.arg("пароль")));
                            return 1;
                        })
                        // Password and second factor in one line, for those who prefer it.
                        .then(argument(Lang.arg("код"), word()).executes(ctx -> {
                            AuthManager m = BastionAuth.manager();
                            if (m == null) return 0;
                            m.tryLogin(ctx.getSource().getPlayerOrThrow(), getString(ctx, Lang.arg("пароль")), getString(ctx, Lang.arg("код")));
                            return 1;
                        })));
    }

    private static LiteralArgumentBuilder<ServerCommandSource> buildChangePassword(String name) {
        return literal(name)
                .then(argument(Lang.arg("старый"), word())
                        .then(argument(Lang.arg("новый"), word())
                                .then(argument(Lang.arg("повтор"), word())
                                        .executes(ctx -> {
                                            AuthManager m = BastionAuth.manager();
                                            if (m == null) return 0;
                                            m.tryChangePassword(ctx.getSource().getPlayerOrThrow(),
                                                    getString(ctx, Lang.arg("старый")),
                                                    getString(ctx, Lang.arg("новый")),
                                                    getString(ctx, Lang.arg("повтор")));
                                            return 1;
                                        }))));
    }

    private static LiteralArgumentBuilder<ServerCommandSource> buildCaptcha(String name) {
        return literal(name)
                .executes(ctx -> {
                    AuthManager m = BastionAuth.manager();
                    if (m == null) return 0;
                    dev.bastionauth.core.BotCaptcha.reopenOrRefresh(ctx.getSource().getPlayerOrThrow(), m);
                    return 1;
                })
                .then(argument(Lang.arg("код"), word()).executes(ctx -> {
                    AuthManager m = BastionAuth.manager();
                    if (m == null) return 0;
                    dev.bastionauth.core.BotCaptcha.handleAnswer(
                            ctx.getSource().getPlayerOrThrow(),
                            getString(ctx, Lang.arg("код")), m);
                    return 1;
                }));
    }

    private static int strict(ServerCommandSource source, Boolean on)
            throws com.mojang.brigadier.exceptions.CommandSyntaxException {
        AuthManager m = BastionAuth.manager();
        if (m == null) return 0;
        m.setOpStrict(source.getPlayerOrThrow(), on);
        return 1;
    }

    private static LiteralArgumentBuilder<ServerCommandSource> adminTree() {
        java.util.function.Predicate<ServerCommandSource> op = src -> CommandManager.ADMINS_CHECK.allows(src.getPermissions());
        return literal("auth")
                // The account's own trail and the panic lock: every player.
                .then(literal("история").executes(ctx -> {
                    AuthManager m = BastionAuth.manager();
                    if (m == null) return 0;
                    m.showHistory(ctx.getSource().getPlayerOrThrow());
                    return 1;
                }))
                .then(literal("history").executes(ctx -> {
                    AuthManager m = BastionAuth.manager();
                    if (m == null) return 0;
                    m.showHistory(ctx.getSource().getPlayerOrThrow());
                    return 1;
                }))
                // An operator's own login policy: password every time, or IP session.
                .then(literal("strict").requires(op).executes(ctx -> strict(ctx.getSource(), null))
                        .then(literal("on").executes(ctx -> strict(ctx.getSource(), true)))
                        .then(literal("off").executes(ctx -> strict(ctx.getSource(), false))))
                .then(literal("строгий").requires(op).executes(ctx -> strict(ctx.getSource(), null))
                        .then(literal("вкл").executes(ctx -> strict(ctx.getSource(), true)))
                        .then(literal("выкл").executes(ctx -> strict(ctx.getSource(), false))))
                .then(literal("lock").executes(ctx -> {
                    AuthManager m = BastionAuth.manager();
                    if (m == null) return 0;
                    m.panicLock(ctx.getSource().getPlayerOrThrow());
                    return 1;
                }))
                .then(literal("2fa").requires(op).then(literal("reset").then(argument(Lang.arg("ник"), word()).executes(ctx -> {
                    AuthManager m = BastionAuth.manager();
                    if (m == null) return 0;
                    m.adminTwoFactorReset(ctx.getSource(), getString(ctx, Lang.arg("ник")));
                    return 1;
                }))))
                .then(literal("unregister").requires(op).then(argument(Lang.arg("ник"), word()).executes(ctx -> {
                    AuthManager m = BastionAuth.manager();
                    if (m == null) return 0;
                    m.adminUnregister(ctx.getSource(), getString(ctx, Lang.arg("ник")));
                    return 1;
                })))
                .then(literal("unlock").requires(op).then(argument(Lang.arg("ник"), word()).executes(ctx -> {
                    AuthManager m = BastionAuth.manager();
                    if (m == null) return 0;
                    m.adminUnlock(ctx.getSource(), getString(ctx, Lang.arg("ник")));
                    return 1;
                })))
                .then(literal("status").requires(op).then(argument(Lang.arg("ник"), word()).executes(ctx -> {
                    AuthManager m = BastionAuth.manager();
                    if (m == null) return 0;
                    m.adminStatus(ctx.getSource(), getString(ctx, Lang.arg("ник")));
                    return 1;
                })))
                .then(literal("links").requires(op).then(argument(Lang.arg("ник"), word()).executes(ctx -> {
                    AuthManager m = BastionAuth.manager();
                    if (m == null) return 0;
                    m.adminLinks(ctx.getSource(), getString(ctx, Lang.arg("ник")));
                    return 1;
                })))
                .then(literal("sessions").requires(op).then(literal("clear").executes(ctx -> {
                    AuthManager m = BastionAuth.manager();
                    if (m == null) return 0;
                    m.adminSessionsClear(ctx.getSource());
                    return 1;
                })))
                .then(literal("lang").requires(op).executes(ctx -> {
                    AuthManager m = BastionAuth.manager();
                    if (m == null) return 0;
                    m.adminLanguage(ctx.getSource(), null);
                    return 1;
                }).then(argument(Lang.arg("язык"), word())
                        .suggests((c, b) -> net.minecraft.command.CommandSource.suggestMatching(Lang.available(), b))
                        .executes(ctx -> {
                            AuthManager m = BastionAuth.manager();
                            if (m == null) return 0;
                            m.adminLanguage(ctx.getSource(), getString(ctx, Lang.arg("язык")));
                            return 1;
                        })))
                .then(literal("antibot").requires(op)
                        .then(literal("status").executes(ctx -> {
                            AuthManager m = BastionAuth.manager();
                            if (m == null) return 0;
                            m.adminAntiBotStatus(ctx.getSource());
                            return 1;
                        }))
                        .then(literal("mode").then(argument("mode", word()).executes(ctx -> {
                            AuthManager m = BastionAuth.manager();
                            if (m == null) return 0;
                            m.adminAntiBotMode(ctx.getSource(), getString(ctx, "mode"));
                            return 1;
                        })))
                        .then(literal("allow").then(argument(Lang.arg("ник"), word()).executes(ctx -> {
                            AuthManager m = BastionAuth.manager();
                            if (m == null) return 0;
                            m.adminAntiBotAllow(ctx.getSource(), getString(ctx, Lang.arg("ник")));
                            return 1;
                        })))
                        .then(literal("clear").executes(ctx -> {
                            AuthManager m = BastionAuth.manager();
                            if (m == null) return 0;
                            m.adminAntiBotClear(ctx.getSource());
                            return 1;
                        }))
                        .then(literal("ban-bot").then(argument(Lang.arg("ник"), word()).executes(ctx -> {
                            AuthManager m = BastionAuth.manager();
                            if (m == null) return 0;
                            m.adminAntiBotBanBot(ctx.getSource(), getString(ctx, Lang.arg("ник")));
                            return 1;
                        }))))
                .then(literal("reglimit").requires(op)
                        .then(literal("status").executes(ctx -> {
                            AuthManager m = BastionAuth.manager();
                            if (m == null) return 0;
                            m.adminRegLimitStatus(ctx.getSource());
                            return 1;
                        }))
                        .then(literal("clear").executes(ctx -> {
                            AuthManager m = BastionAuth.manager();
                            if (m == null) return 0;
                            m.adminRegLimitClear(ctx.getSource());
                            return 1;
                        })))
                .then(literal("reload").requires(op).executes(ctx -> {
                    AuthManager m = BastionAuth.manager();
                    if (m == null) return 0;
                    m.adminReload(ctx.getSource());
                    return 1;
                }));
    }

    private AuthCommands() {}
}
