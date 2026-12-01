package dev.emotecraftmusic;

import java.net.URI;
import java.util.List;

import static dev.emotecraftmusic.RuntimeSetup.Tool;

/** Immutable provider pins; never consult a network manifest at runtime. */
final class RuntimeCatalog {
    enum Format { ZIP, TAR_GZ }

    private static final URI TUNA = URI.create("https://mirrors.tuna.tsinghua.edu.cn");

    record Asset(Tool tool, String platform, String version, List<URI> sources, Format format, long archiveBytes,
                 String archiveHash, String entry, long binaryBytes, String binaryHash) {
        Asset {
            sources = List.copyOf(sources);
            if (!version.matches("[A-Za-z0-9][A-Za-z0-9.-]*") || !platform.matches("(win|linux|darwin)-(x64|arm64)")
                    || sources.isEmpty() || sources.stream().anyMatch(url -> !"https".equals(url.getScheme())
                            || url.getHost() == null || url.getUserInfo() != null || url.getFragment() != null)
                    || archiveBytes <= 0 || archiveBytes > 128L * 1024 * 1024
                    || binaryBytes <= 0 || binaryBytes > 256L * 1024 * 1024
                    || !archiveHash.matches("[a-f0-9]{64}") || !binaryHash.matches("[a-f0-9]{64}")) {
                throw new IllegalArgumentException("Invalid runtime pin");
            }
        }
    }

    static String filename(Tool tool, String platform) {
        return (tool == Tool.NODE ? "node" : "ffmpeg") + (platform.startsWith("win-") ? ".exe" : "");
    }

    static Asset asset(Tool tool, String platform) {
        if (platform == null) return null;
        // Archive digests: https://nodejs.org/dist/v24.22.3/SHASUMS256.txt
        // and https://pypi.org/pypi/imageio-ffmpeg/0.8.1/json (project wheel file digests).
        // Executable digests are from the exact entries in those verified archives.
        return switch (tool.name() + ":" + platform) {
            case "FFMPEG:darwin-arm64" -> pin(tool, platform,
                    "imageio-ffmpeg-0.8.1",
                    "https://files.pythonhosted.org/packages/2b/47/9f9b654f853598bae0850fa22bba168103e45d31b5a2a893ed474f28d54a/imageio_ffmpeg-0.8.1-py3-none-macosx_12_0_arm64.whl",
                    Format.ZIP, 22625474, "5636d691e36e5274b13fe38182b1f627b2e35dcecc63944012c2470f9484fc45",
                    "imageio_ffmpeg/binaries/ffmpeg-macos-aarch64-v9.0", 52070376, "591260c945d0eef150e3bf82b0ef988bd36a9cecc18ff05d6679617159f0a95e");
            case "FFMPEG:darwin-x64" -> pin(tool, platform,
                    "imageio-ffmpeg-0.8.1",
                    "https://files.pythonhosted.org/packages/da/24/2c3a7c69453bfb8374ddbbb5007346bad4a4247bc86882f3521cd615f929/imageio_ffmpeg-0.8.1-py3-none-macosx_10_13_x86_64.whl",
                    Format.ZIP, 26974382, "9538a10e598257263b5de1a1c1b86e7603417bc219245b1e279b452e5e48cc20",
                    "imageio_ffmpeg/binaries/ffmpeg-macos-x86_64-v9.0.2", 80827688, "a45b462cf91ed89148ae218c4577e30896485d7a6792c3673bcf5f823fa01b63");
            case "FFMPEG:linux-arm64" -> pin(tool, platform,
                    "imageio-ffmpeg-0.8.1",
                    "https://files.pythonhosted.org/packages/53/02/e139e53a71f33f728cb2ce6c1124edc29e4c008427923f01a4d37f9a1867/imageio_ffmpeg-0.8.1-py3-none-manylinux_2_28_aarch64.whl",
                    Format.ZIP, 60956631, "fad3176f859b25869e60a8ed79957d4e3ed74a97a95e5f0cdcb91455f6c6d00e",
                    "imageio_ffmpeg/binaries/ffmpeg-linux-aarch64-v9.0.2", 130865896, "0b0b5ac30495b4e07ce1321b8d58200f901f57782884a8b6b264c7528c2c9e77");
            case "FFMPEG:linux-x64" -> pin(tool, platform,
                    "imageio-ffmpeg-0.8.1",
                    "https://files.pythonhosted.org/packages/de/0f/49292fbef69ee10ebcf97bb741602521caafcc6966d5fa1a2b868cc15655/imageio_ffmpeg-0.8.1-py3-none-manylinux_2_28_x86_64.whl",
                    Format.ZIP, 67998402, "050d6850601c3b3890bd2b28306f3b842b3daea390a561101174375a1c460bda",
                    "imageio_ffmpeg/binaries/ffmpeg-linux-x86_64-v9.0.2", 172692552, "0d709a0bed1a43f24cd2c420878c63afea4580671b6949ad19ed124572f3bc3d");
            case "FFMPEG:win-arm64" -> pin(tool, platform,
                    "imageio-ffmpeg-0.8.1",
                    "https://files.pythonhosted.org/packages/ee/39/ab95a2afd202772a69aab1fa5015f13b038f289c8617242cc5eebd0ec0e1/imageio_ffmpeg-0.8.1-py3-none-win_arm64.whl",
                    Format.ZIP, 37499681, "0b7079e63dc34f97e43db5a5b7b9efb85edc1c6623313e0a4a17ebc7c2ce7a51",
                    "imageio_ffmpeg/binaries/ffmpeg-win-aarch64-v9.0.1.exe", 78507008, "a169b9d26b2380be66211022525c9ac16affc923ba05b561024e57c5ed4281f9");
            case "FFMPEG:win-x64" -> pin(tool, platform,
                    "imageio-ffmpeg-0.8.1",
                    "https://files.pythonhosted.org/packages/82/0c/a1d49f3dd2688bd750b4986f8e271ad11f8e729a896070ea25f587b44da8/imageio_ffmpeg-0.8.1-py3-none-win_amd64.whl",
                    Format.ZIP, 38893483, "f27ca4cb85e2d4946deedbce1a81245dfd942a2bcf94b53676fb3956aa95bf1b",
                    "imageio_ffmpeg/binaries/ffmpeg-win-x86_64-v9.0.2.exe", 105423872, "3256173f3f8bffd7df12227c68adf68025edb1832273a9530688a7bb1ed8edec");
            case "NODE:darwin-arm64" -> pin(tool, platform,
                    "24.22.3",
                    "https://nodejs.org/dist/v24.22.3/node-v24.22.3-darwin-arm64.tar.gz",
                    Format.TAR_GZ, 53084299, "ff6e17d4874b76d272212b908cc020d6e815fba5a6c7eaaa06add725840307fd",
                    "node-v24.22.3-darwin-arm64/bin/node", 122586000, "ba7073582822078d8c90bca3facacc46690bc5366fab4b815aeef9148cd6e854");
            case "NODE:darwin-x64" -> pin(tool, platform,
                    "24.22.3",
                    "https://nodejs.org/dist/v24.22.3/node-v24.22.3-darwin-x64.tar.gz",
                    Format.TAR_GZ, 54395976, "977614af0504c81045e7fd85596dbca0e5f951b96681516dadafedcca8c447f7",
                    "node-v24.22.3-darwin-x64/bin/node", 125755312, "796184b9a19ed300b1ba7cd0f7e49558fee9fc0f05080bb036025490a5a2edf3");
            case "NODE:linux-arm64" -> pin(tool, platform,
                    "24.22.3",
                    "https://nodejs.org/dist/v24.22.3/node-v24.22.3-linux-arm64.tar.gz",
                    Format.TAR_GZ, 58051304, "261af2af250dfd7e9f25cf151d1b2713a0adf8f10a9ad116c4947f68627affe8",
                    "node-v24.22.3-linux-arm64/bin/node", 123446736, "8f9c2a55879e9705cb285b6cdd649d95df642c6720f052cb30f300d2677da99f");
            case "NODE:linux-x64" -> pin(tool, platform,
                    "24.22.3",
                    "https://nodejs.org/dist/v24.22.3/node-v24.22.3-linux-x64.tar.gz",
                    Format.TAR_GZ, 58330843, "061ec3e3062115705b56b51fa9cc330ab50d34b6969387d4e4b1a50c6809acc2",
                    "node-v24.22.3-linux-x64/bin/node", 126891984, "a7ec1b37e6ff9d187e4198c5b6df9a4eb1c74dd31804fb3bac55cc4ceca1ac01");
            case "NODE:win-arm64" -> pin(tool, platform,
                    "24.22.3",
                    "https://nodejs.org/dist/v24.22.3/node-v24.22.3-win-arm64.zip",
                    Format.ZIP, 33802073, "b3cc74a295b39d4f273271e96f58c06dd2b35757ca12abec64c7d0598b434f14",
                    "node-v24.22.3-win-arm64/node.exe", 82173768, "172e320db179ce416fc012b96b9917dacfb442beb081de57c4deaed7b5a24644");
            case "NODE:win-x64" -> pin(tool, platform,
                    "24.22.3",
                    "https://nodejs.org/dist/v24.22.3/node-v24.22.3-win-x64.zip",
                    Format.ZIP, 37762649, "e612af99f626ab415ea225af6bce5c971feb448cb5cae250bb1c3fa50c5f7d9f",
                    "node-v24.22.3-win-x64/node.exe", 93944648, "86fc4785327db5f5c7558dc6156c543b433c313e813a222e088086222ab4afa6");
            default -> null;
        };
    }

    private static Asset pin(Tool tool, String platform, String version, String url, Format format, long archiveBytes,
                             String archiveHash, String entry, long binaryBytes, String binaryHash) {
        URI upstream = URI.create(url);
        String path = upstream.getRawPath();
        URI mirror = TUNA.resolve(switch (tool) {
            case NODE -> "/nodejs-release/" + path.substring("/dist/".length());
            case FFMPEG -> "/pypi/web" + path;
        });
        return new Asset(tool, platform, version, List.of(mirror, upstream), format,
                archiveBytes, archiveHash, entry, binaryBytes, binaryHash);
    }

    private RuntimeCatalog() {}
}
