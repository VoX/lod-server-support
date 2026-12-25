package dev.vox.lss.networking.client;

import net.minecraft.world.scores.Scoreboard;
import net.minecraft.world.scores.Team;

/**
 * Vanilla's team name-tag ladder ({@code LivingEntityRenderer.shouldShowName} minus its distance
 * clauses), shared by the Fabric far-player renderer and the Xaero map markers (far players on
 * maps plan §3.6). It lives here, not in the renderer, because NeoForge 26.3 has no far-player
 * renderer and the markers still need the rule there. Keyed by player NAME: a far player has no
 * entity on this client, and the scoreboard resolves a team by name.
 */
public final class FarPlayerNameTagRule {
    private FarPlayerNameTagRule() {}

    /** The ladder, verbatim: {@code visible} is "not invisible to the local player". */
    public static boolean nameVisible(Team team, Team own, boolean visible) {
        if (team == null) return visible;
        return switch (team.getNameTagVisibility()) {
            case ALWAYS -> visible;
            case NEVER -> false;
            case HIDE_FOR_OTHER_TEAMS -> own == null ? visible
                    : team.isAlliedTo(own) && (team.canSeeFriendlyInvisibles() || visible);
            case HIDE_FOR_OWN_TEAM -> own == null ? visible : !team.isAlliedTo(own) && visible;
        };
    }

    /** Whether the team rule hides the far player called {@code name} from the local player whose
     *  team is {@code own} (a far player is never invisible here: the server leaves invisible
     *  players out of the far-player feed). */
    public static boolean hiddenByTeam(Scoreboard scoreboard, String name, Team own) {
        if (scoreboard == null || name == null) return false;
        return !nameVisible(scoreboard.getPlayersTeam(name), own, true);
    }
}
