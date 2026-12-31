/*
 * This file is part of Baritone.
 *
 * Baritone is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Lesser General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * Baritone is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Lesser General Public License for more details.
 *
 * You should have received a copy of the GNU Lesser General Public License
 * along with Baritone.  If not, see <https://www.gnu.org/licenses/>.
 */

package baritone.utils;

import baritone.api.utils.IPlayerContext;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.component.SwingAnimation;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;

/**
 * @author Brady
 * @since 8/25/2018
 */
public final class BlockBreakHelper {
    private final IPlayerContext ctx;
    private boolean wasHitting;

    BlockBreakHelper(IPlayerContext ctx) {
        this.ctx = ctx;
    }

    public void stopBreakingBlock() {
        // The player controller will never be null, but the player can be
        if (ctx.player() != null && wasHitting) {
            ctx.playerController().setHittingBlock(false);
            ctx.playerController().resetBlockRemoving();
            wasHitting = false;
        }
    }

    public void tick(boolean isLeftClick) {
        HitResult trace = BlockAim.rayTrace(ctx);
        boolean isBlockTrace = trace != null && trace.getType() == HitResult.Type.BLOCK;

        if (isLeftClick && isBlockTrace) {
            BlockHitResult hit = (BlockHitResult) trace;
            // Keep vanilla's controller in charge of starting, advancing and finishing the break.
            // continueDestroyBlock also owns the vanilla destroyDelay between blocks; replacing
            // it with a fixed timer makes fast tools pause longer than vanilla does.
            ctx.playerController().setHittingBlock(wasHitting);
            if (ctx.playerController().onPlayerDamageBlock(hit.getBlockPos(), hit.getDirection())) {
                ctx.player().swing(InteractionHand.MAIN_HAND, SwingAnimation.DEFAULT, false);
            }
            // if true, we're breaking a block. if false, we broke the block this tick
            wasHitting = !ctx.playerController().hasBrokenBlock();
            // this value will be reset by the MC client handling mouse keys
            // since we're not spoofing the click keybind to the client, the client will stop the break if isDestroyingBlock is true
            // we store and restore this value on the next tick to determine if we're breaking a block
            ctx.playerController().setHittingBlock(false);
        } else {
            if (wasHitting) {
                // The click was released (pause, target invalid, aim lost). Stop the vanilla
                // destroy state too; previously only the first pause transition did this, so a
                // deep pause (waiting for drops) could keep the old block-break action alive.
                ctx.playerController().setHittingBlock(false);
                ctx.playerController().resetBlockRemoving();
            }
            wasHitting = false;
        }
    }
}
