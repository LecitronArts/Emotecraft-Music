package dev.emotecraftmusic.mixin;

import dev.emotecraftmusic.MusicMod;
import io.github.kosmx.emotes.main.mixinFunctions.IPlayerEntity;
import net.minecraft.world.entity.Avatar;
import net.minecraft.world.entity.Pose;
import org.spongepowered.asm.mixin.Mixin;

@Mixin(Avatar.class)
abstract class MusicAvatarMixin implements IPlayerEntity {
    @Override
    public void initEmotePerspective() {
        if (!MusicMod.startingMusic(this)) IPlayerEntity.super.initEmotePerspective();
    }

    @Override
    public void emotecraft$playerEntersInvalidPose() {
        Pose pose = ((Avatar) (Object) this).getPose();
        if ((pose == Pose.CROUCHING || pose == Pose.SWIMMING || pose == Pose.FALL_FLYING)
                && MusicMod.ownsPlayback(this)) return;
        IPlayerEntity.super.emotecraft$playerEntersInvalidPose();
    }
}
