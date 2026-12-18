package dev.vox.lss.networking.client;

import com.mojang.brigadier.CommandDispatcher;
import net.minecraft.SharedConstants;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.SuggestionBox;
import net.minecraft.commands.suggestions.SuggestionContext;
import net.minecraft.server.Bootstrap;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.Mockito.mock;

/**
 * LINE FLAVOR (26.4). The client's command list is a {@code SuggestionBox}, which hands
 * out no dispatcher; {@code ClientCommandActions.commandListHas} asks the root that a
 * parse of nothing returns. That is one expression against the game's own class, and it
 * decides whether the extra client command name steps aside for a server command
 * ({@code ExtraCommandRootGuard}, whose own rule is pinned in {@code common}). This holds
 * the expression to the real {@code SuggestionBox}: the root it finds has the tree's
 * root commands and nothing else, and it is the box's own root every time.
 */
class ClientCommandListRootTest {

    static {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    private static SuggestionBox boxOf(String... roots) {
        var dispatcher = new CommandDispatcher<CommandSourceStack>();
        for (String root : roots) {
            dispatcher.register(Commands.literal(root)
                    .executes(context -> 1)
                    .then(Commands.literal("inner").executes(context -> 1)));
        }
        return SuggestionBox.fromFullTree(dispatcher);
    }

    @Test
    void theRootOfABoxHasTheTreesRootCommandsAndNothingElse() {
        var context = mock(SuggestionContext.class);
        var box = boxOf("lss", "lsslod");
        var root = ClientCommandActions.rootOf(box, context);
        assertNotNull(root.getChild("lss"), "a server command of that name is seen");
        assertNotNull(root.getChild("lsslod"));
        assertNull(root.getChild("vss"), "a name the tree does not have");
        assertNull(root.getChild("inner"), "a child of a command is not a root command");
        assertNotNull(root.getChild("lss").getChild("inner"), "the root is the real tree, not a copy of its top");
    }

    @Test
    void theRootIsTheBoxsOwnEveryTimeAndAnotherBoxHasAnother() {
        var context = mock(SuggestionContext.class);
        var box = boxOf("lss");
        assertSame(ClientCommandActions.rootOf(box, context), ClientCommandActions.rootOf(box, context),
                "what a loader merges into the box's tree is seen by the next question");
        var without = boxOf("other");
        assertNotSame(box, without, "the game makes a new box for every list the server sends");
        assertNull(ClientCommandActions.rootOf(without, context).getChild("lss"));
        assertNull(ClientCommandActions.rootOf(SuggestionBox.EMPTY, context).getChild("lss"),
                "before the server has sent a list");
    }
}
