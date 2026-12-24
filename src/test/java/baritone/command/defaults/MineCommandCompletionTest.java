/*
 * This file is part of Baritone.
 *
 * Baritone is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Lesser General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package baritone.command.defaults;

import baritone.api.IBaritone;
import baritone.api.command.argument.ICommandArgument;
import baritone.command.argument.ArgConsumer;
import baritone.command.argument.CommandArguments;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import org.junit.BeforeClass;
import org.junit.Test;

import java.lang.reflect.Proxy;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.Assert.assertTrue;

public class MineCommandCompletionTest {

    @BeforeClass
    public static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    private static MineCommand command() {
        IBaritone baritone = (IBaritone) Proxy.newProxyInstance(
                MineCommandCompletionTest.class.getClassLoader(),
                new Class<?>[]{IBaritone.class},
                (proxy, method, args) -> null
        );
        return new MineCommand(baritone);
    }

    private static List<String> complete(String arg) throws Exception {
        List<ICommandArgument> args = CommandArguments.from(arg, true);
        return command().tabComplete("mine", new ArgConsumer(null, args)).collect(Collectors.toList());
    }

    @Test
    public void completesBlockTagsWithTheMinecraftNamespace() throws Exception {
        List<String> mine = complete("#mine");
        assertTrue(mine.contains("#minecraft:"));
        assertTrue(MineCommand.completeTagSelectors("#minecraft:", Stream.of("#minecraft:ores"))
                .collect(Collectors.toList()).contains("#minecraft:ores"));
        assertTrue(MineCommand.completeTagSelectors("#ores", Stream.of("#minecraft:ores"))
                .collect(Collectors.toList()).contains("#minecraft:ores"));
    }
}
