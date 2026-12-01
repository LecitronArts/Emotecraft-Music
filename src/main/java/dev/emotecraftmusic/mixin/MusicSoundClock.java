package dev.emotecraftmusic.mixin;

import io.github.kosmx.emotes.common.opus.OpusSound;
import io.github.kosmx.emotes.main.emotePlay.instances.EmoteSoundInstance;
import net.minecraft.world.entity.Avatar;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

import java.util.function.IntSupplier;

@Mixin(EmoteSoundInstance.class)
public interface MusicSoundClock {
    @Accessor("ownPlaying")
    static EmoteSoundInstance emusic$current() { throw new AssertionError(); }

    @Accessor("avatar") Avatar emusic$avatar();
    @Accessor("sound") OpusSound emusic$sound();
    @Accessor("ticked") long emusic$ticked();
    @Accessor("ticked") void emusic$ticked(long millis);
    @Accessor("remaining") long emusic$remaining();
    @Accessor("position") IntSupplier emusic$position();
}
