package com.winlator.container;

import android.content.Context;
import android.os.Handler;
import android.util.Log;

// import com.winlator.R;
import app.gamenative.R;
import app.gamenative.mcp.McpLaunchSession;
import app.gamenative.utils.downloader.ContainerFilesDownloaderKt;
import app.gamenative.utils.downloader.ProgressCallback;
import com.winlator.box86_64.Box86_64Preset;
import com.winlator.contents.ContentsManager;
import com.winlator.core.Callback;
import com.winlator.core.FileUtils;
import com.winlator.core.OnExtractFileListener;
import com.winlator.core.SharedComponents;
import com.winlator.core.TarCompressorUtils;
import com.winlator.core.WineInfo;
import com.winlator.core.WineThemeManager;
import com.winlator.xenvironment.ImageFs;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

public class ContainerManager {
    private final ArrayList<Container> containers = new ArrayList<>();
    private final File homeDir;
    private final Context context;

    public ContainerManager(Context context) {
        this.context = context;
        File rootDir = ImageFs.find(context).getRootDir();
        homeDir = new File(rootDir, "home");
        loadContainers();
    }

    public ArrayList<Container> getContainers() {
        return containers;
    }

    private void loadContainers() {
        containers.clear();

        File[] files = homeDir.listFiles();
        if (files != null) {
            for (File file : files) {
                if (file.isDirectory()) {
                    if (file.getName().startsWith(ImageFs.USER+"-")) {
                        String containerId = file.getName().replace(ImageFs.USER+"-", "");
                        Container container = loadContainer(containerId, new File(homeDir, ImageFs.USER+"-"+containerId));
                        if (container != null) containers.add(container);
                    }
                }
            }
        }
    }

    /** Loads a container from its config file, or from the backup if the config file can't be read. */
    static Container loadContainer(String containerId, File rootDir) {
        Container container = readContainer(containerId, rootDir, false);
        if (container != null) return container;

        container = readContainer(containerId, rootDir, true);
        if (container == null) return null;

        Log.w("ContainerManager", "Loaded container " + containerId + " from its config backup");
        // Other code reads the config file directly, so repair it too. A missing file is left alone,
        // because the container may be in the middle of being deleted.
        File configFile = container.getConfigFile();
        if (configFile.isFile()) FileUtils.writeString(configFile, FileUtils.readString(container.getConfigBackupFile()));
        return container;
    }

    private static Container readContainer(String containerId, File rootDir, boolean fromBackup) {
        Container container = new Container(containerId);
        container.setRootDir(rootDir);
        File file = fromBackup ? container.getConfigBackupFile() : container.getConfigFile();
        if (!file.isFile()) return null;
        try {
            String content = FileUtils.readString(file);
            if (content.trim().isEmpty()) {
                Log.w("ContainerManager", file.getName() + " is empty for container " + containerId);
                return null;
            }
            JSONObject overrides = McpLaunchSession.configOverrides(containerId);
            if (overrides != null) container.loadDataForLaunch(new JSONObject(content), overrides);
            else container.loadData(new JSONObject(content));
            return container;
        } catch (Exception e) {
            // Catch ALL exceptions, so one bad container doesn't stop the others from loading
            Log.w("ContainerManager", "Could not load container " + containerId + " from " + file.getName() + ": " + e.getMessage());
            return null;
        }
    }

    /**
     * Renames the folder of a container that can't be loaded, so a new one can be made without deleting the
     * saves in it. The name still has the container prefix and a "(" suffix, like a duplicated container, so
     * the storage screen lists it under the game and can delete it.
     */
    public static boolean setAsideBrokenContainer(File containerDir) {
        File target = new File(containerDir.getParentFile(), containerDir.getName() + "(broken)");
        for (int i = 2; target.exists(); i++) {
            target = new File(containerDir.getParentFile(), containerDir.getName() + "(broken " + i + ")");
        }
        boolean moved = containerDir.renameTo(target);
        Log.w("ContainerManager", (moved ? "Moved broken container to " : "Couldn't move broken container to ") + target.getName());
        return moved;
    }

    public void activateContainer(Container container) {
        container.setRootDir(new File(homeDir, ImageFs.USER+"-"+container.id));
        File file = new File(homeDir, ImageFs.USER);
        file.delete();
        FileUtils.symlink("./"+ImageFs.USER+"-"+container.id, file.getPath());
    }

    public void createContainerAsync(String containerId, final JSONObject data, Callback<Container> callback) {
        final Handler handler = new Handler();
        Executors.newSingleThreadExecutor().execute(() -> {
            final Container container = createContainer(containerId, data);
            handler.post(() -> callback.call(container));
        });
    }
    public Future<Container> createContainerFuture(String containerId, final JSONObject data) {
        return Executors.newSingleThreadExecutor().submit(() -> createContainer(containerId, data));
    }

    public void duplicateContainerAsync(Container container, Runnable callback) {
        final Handler handler = new Handler();
        Executors.newSingleThreadExecutor().execute(() -> {
            duplicateContainer(container);
            handler.post(callback);
        });
    }

    public void removeContainerAsync(Container container, Runnable callback) {
        final Handler handler = new Handler();
        Executors.newSingleThreadExecutor().execute(() -> {
            removeContainer(container);
            handler.post(callback);
        });
    }

    public Container createContainer(String containerId, JSONObject data) {
        try {
            data.put("id", containerId);

            File containerDir = new File(homeDir, ImageFs.USER+"-"+containerId);
            if (!containerDir.mkdirs()) return null;

            Container container = new Container(containerId);
            container.setRootDir(containerDir);
            container.loadData(data);
            ContentsManager contentsManager = new ContentsManager(context);

            boolean isMainWineVersion = !data.has("wineVersion") || WineInfo.isMainWineVersion(data.getString("wineVersion"));
            if (!isMainWineVersion) container.setWineVersion(data.getString("wineVersion"));

            boolean thin = ContainerOverlay.isEligible(container) && createThinPrefix(container, contentsManager);
            if (!thin && !extractContainerPatternFile(container.getWineVersion(), contentsManager, containerDir, null)) {
                Log.w("Container Manager", "Failed to extract container pattern, deleting container directory...");
                FileUtils.delete(containerDir);
                return null;
            }

            container.saveData();
            containers.add(container);
            return container;
        }
        catch (JSONException e) {
            Log.e("ContainerManager", "Failed to create container: " + e);
        }
        return null;
    }

    private boolean createThinPrefix(Container container, ContentsManager contentsManager) {
        contentsManager.syncContents();
        File baseWine = BasePrefix.ensure(context, contentsManager, container.getWineVersion());
        File wineDir = new File(container.getRootDir(), ".wine");
        if (baseWine != null && ContainerOverlay.createThinPrefix(baseWine, wineDir)) {
            container.setBasePrefix(ContainerOverlay.canonicalHostPath(baseWine));
            return true;
        }
        Log.w("ContainerManager", "Thin prefix creation failed, using a full prefix for " + container.id);
        FileUtils.delete(wineDir);
        return false;
    }

    private void duplicateContainer(Container srcContainer) {
        // Generate a unique ID by appending (1), (2), etc. to the original ID
        String baseId = srcContainer.id;
        String newId = generateUniqueContainerId(baseId);

        File dstDir = new File(homeDir, ImageFs.USER+"-"+newId);
        if (!dstDir.mkdirs()) return;

        if (!FileUtils.copy(srcContainer.getRootDir(), dstDir, (file) -> FileUtils.chmod(file, 0771))) {
            FileUtils.delete(dstDir);
            return;
        }

        Container dstContainer = new Container(newId);
        dstContainer.setRootDir(dstDir);
        dstContainer.setName(srcContainer.getName()+" ("+context.getString(R.string.copy)+")");
        dstContainer.setScreenSize(srcContainer.getScreenSize());
        dstContainer.setEnvVars(srcContainer.getEnvVars());
        dstContainer.setCPUList(srcContainer.getCPUList());
        dstContainer.setCPUListWoW64(srcContainer.getCPUListWoW64());
        dstContainer.setGraphicsDriver(srcContainer.getGraphicsDriver());
        dstContainer.setDXWrapper(srcContainer.getDXWrapper());
        dstContainer.setDXWrapperConfig(srcContainer.getDXWrapperConfig());
        dstContainer.setAudioDriver(srcContainer.getAudioDriver());
        dstContainer.setWinComponents(srcContainer.getWinComponents());
        dstContainer.setDrives(srcContainer.getDrives());
        dstContainer.setShowFPS(srcContainer.isShowFPS());
        dstContainer.setWoW64Mode(srcContainer.isWoW64Mode());
        dstContainer.setStartupSelection(srcContainer.getStartupSelection());
        dstContainer.setBox86Preset(srcContainer.getBox86Preset());
        dstContainer.setBox64Preset(srcContainer.getBox64Preset());
        dstContainer.setBox64Version(srcContainer.getBox64Version());
        dstContainer.setBox86Version(srcContainer.getBox86Version());
        dstContainer.setDesktopTheme(srcContainer.getDesktopTheme());
        dstContainer.setRcfileId(srcContainer.getRCFileId());
        dstContainer.setWineVersion(srcContainer.getWineVersion());
        dstContainer.setContainerVariant(srcContainer.getContainerVariant());
        dstContainer.setBasePrefix(srcContainer.getBasePrefix());
        ContainerOverlay.copyTree(new File(srcContainer.getRootDir(), ".wine/" + ContainerOverlay.OVERLAY_DIR),
                new File(dstDir, ".wine/" + ContainerOverlay.OVERLAY_DIR), true);
        dstContainer.saveData();

        containers.add(dstContainer);
    }

    private String generateUniqueContainerId(String baseId) {
        // If the base ID doesn't exist, use it as-is
        if (!hasContainer(baseId)) {
            return baseId;
        }

        // Try baseId(1), baseId(2), etc. until we find a unique one
        int counter = 1;
        String candidateId;
        do {
            candidateId = baseId + "(" + counter + ")";
            counter++;
        } while (hasContainer(candidateId));

        return candidateId;
    }

    private void removeContainer(Container container) {
        if (FileUtils.delete(container.getRootDir())) containers.remove(container);
    }

    public ArrayList<Shortcut> loadShortcuts() {
        ArrayList<Shortcut> shortcuts = new ArrayList<>();
        for (Container container : containers) {
            File desktopDir = container.getDesktopDir();
            File[] files = desktopDir.listFiles();
            if (files != null) {
                for (File file : files) {
                    if (file.getName().endsWith(".desktop")) shortcuts.add(new Shortcut(container, file));
                }
            }
        }

        shortcuts.sort(Comparator.comparing(a -> a.name));
        return shortcuts;
    }

    public boolean hasContainer(String id) {
        for (Container container : containers) if (container.id.equals(id)) return true;
        return false;
    }

    public Container getContainerById(String id) {
        for (Container container : containers) if (container.id.equals(id)) return container;
        return null;
    }

    /**
     * Extracts the Wine prefix pack from a custom Wine installation.
     * Checks for prefixPack.tzst or prefixPack.txz and uses the appropriate decompression algorithm.
     *
     * @param wineInstallPath Path to the Wine installation root directory
     * @param destinationDir Directory where the prefix should be extracted
     * @return true if extraction succeeded, false otherwise
     */
    private static boolean extractPrefixPack(String wineInstallPath, File destinationDir) {
        if (wineInstallPath == null || wineInstallPath.isEmpty()) {
            return false;
        }

        File tzstFile = new File(wineInstallPath, "prefixPack.tzst");
        if (tzstFile.exists()) {
            return TarCompressorUtils.extract(TarCompressorUtils.Type.ZSTD, tzstFile, destinationDir);
        }

        File txzFile = new File(wineInstallPath, "prefixPack.txz");
        if (txzFile.exists()) {
            return TarCompressorUtils.extract(TarCompressorUtils.Type.XZ, txzFile, destinationDir);
        }

        Log.d("ContainerManager", "No prefixPack found, returning false");
        return false;
    }

    private void deleteCommonDlls(String dstName,
                                  JSONObject commonDlls,
                                  File containerDir) throws JSONException {
        // Get the list of DLL names for the given destination folder
        JSONArray dlnames = commonDlls.getJSONArray(dstName);

        for (int i = 0; i < dlnames.length(); i++) {
            String dlname = dlnames.getString(i);

            // Compose full path to the target DLL inside the Wine prefix
            File targetFile = new File(containerDir,
                    ".wine/drive_c/windows/" + dstName + "/" + dlname);

            // Delete if present
            Log.d("Extraction", "Attempting to delete: " + targetFile.getPath());
            if (targetFile.exists()) {
                //noinspection ResultOfMethodCallIgnored  // intentional, we don't care about the boolean
                targetFile.delete();
            }
        }
    }

    private void extractCommonDlls(String srcName, String dstName, JSONObject commonDlls, File containerDir, OnExtractFileListener onExtractFileListener) throws JSONException {
        File srcDir = new File(ImageFs.find(context).getRootDir(), "/opt/wine/lib/wine/"+srcName);
        JSONArray dlnames = commonDlls.getJSONArray(dstName);

        for (int i = 0; i < dlnames.length(); i++) {
            String dlname = dlnames.getString(i);
            File dstFile = new File(containerDir, ".wine/drive_c/windows/"+dstName+"/"+dlname);
            if (onExtractFileListener != null) {
                dstFile = onExtractFileListener.onExtractFile(dstFile, 0);
                if (dstFile == null) continue;
            }
            FileUtils.copy(new File(srcDir, dlname), dstFile);
        }
    }

    private void extractCommonDlls(WineInfo wineInfo, String srcName, String dstName, File containerDir, OnExtractFileListener onExtractFileListener) throws JSONException {
        Log.d("Extraction", "extracting common dlls for bionic: " + srcName);
        File srcDir = new File(wineInfo.path + "/lib/wine/" + srcName);

        File[] srcfiles = srcDir.listFiles(file -> file.isFile());

        for (File file : srcfiles) {
            String dllName = file.getName();
            if (dllName.equals("iexplore.exe") && wineInfo.isArm64EC() && srcName.equals("aarch64-windows"))
                file = new File(wineInfo.path + "/lib/wine/" + "i386-windows/iexplore.exe");
            File dstFile = new File(containerDir, ".wine/drive_c/windows/" + dstName + "/" + dllName);
            if (dstFile.exists()) continue;
            if (onExtractFileListener != null ) {
                Log.d("Extraction", "extracting " + dstFile);
                dstFile = onExtractFileListener.onExtractFile(dstFile, 0);
                if (dstFile == null) continue;
            }
            Log.d("Extraction", "linking " + file + " to " + dstFile);
            FileUtils.copy(file, dstFile);
        }
    }

    public boolean extractContainerPatternCommon(File containerDir, OnExtractFileListener onExtractFileListener) {
        return extractContainerPatternCommonArchive(containerDir, onExtractFileListener);
    }

    public boolean extractContainerPatternCommonWfm(File containerDir, OnExtractFileListener onExtractFileListener) {
        File expectedWfm = new File(
                containerDir,
                "home/xuser/.wine/drive_c/windows/wfm.exe"
        ).getAbsoluteFile();
        File parentDir = expectedWfm.getParentFile();
        if (parentDir == null ||
                (!parentDir.isDirectory() && !parentDir.mkdirs() && !parentDir.isDirectory())) {
            Log.e("Extraction", "Failed to create WFM destination directory");
            return false;
        }
        final File[] selectedWfm = {null};
        boolean extracted = extractContainerPatternCommonArchive(containerDir, (file, size) -> {
            if (!file.getAbsoluteFile().equals(expectedWfm)) return null;
            selectedWfm[0] = onExtractFileListener != null
                    ? onExtractFileListener.onExtractFile(file, size)
                    : file;
            return selectedWfm[0];
        });
        return extracted && selectedWfm[0] != null &&
                selectedWfm[0].isFile() && selectedWfm[0].length() > 0;
    }

    private boolean extractContainerPatternCommonArchive(File containerDir, OnExtractFileListener onExtractFileListener) {
        Log.d("Extraction", "extracting container_pattern_common.tzst");
        File componentFile = ContainerFilesDownloaderKt.ensureContainerFileAvailableBlocking(context, "container_pattern_common", new ProgressCallback() {
            @Override
            public void onProgress(float progress) {
                Log.d("Extraction", "Downloading container_pattern_common: " + (int)(progress * 100) + "%");
            }
        });

        if (componentFile == null) {
            Log.d("Extraction", "Using bundled asset for container_pattern_common");
            return SharedComponents.extractAndLink(context, "container_pattern_common", TarCompressorUtils.Type.ZSTD, "container_pattern_common.tzst", containerDir, onExtractFileListener);
        } else {
            Log.d("Extraction", "Using downloaded file for container_pattern_common: " + componentFile.getAbsolutePath());
            return SharedComponents.extractAndLink(context, "container_pattern_common", TarCompressorUtils.Type.ZSTD, componentFile, containerDir, onExtractFileListener);
        }
    }

    public boolean extractContainerPatternFile(String wineVersion, ContentsManager contentsManager, File containerDir, OnExtractFileListener onExtractFileListener) {
        WineInfo wineInfo = WineInfo.fromIdentifier(context, contentsManager, wineVersion);
        if (WineInfo.isMainWineVersion(wineVersion)) {
            Log.d("Extraction", "extracting container_pattern_gamenative.tzst");
            File componentFile = ContainerFilesDownloaderKt.ensureContainerFileAvailableBlocking(context, "container_pattern_gamenative", new ProgressCallback() {
                @Override
                public void onProgress(float progress) {
                    Log.d("Extraction", "Downloading container_pattern_gamenative: " + (int)(progress * 100) + "%");
                }
            });
            boolean result;
            if (componentFile == null) {
                Log.d("Extraction", "Using bundled asset for container_pattern_gamenative");
                result = TarCompressorUtils.extract(TarCompressorUtils.Type.ZSTD, context.getAssets(), "container_pattern_gamenative.tzst", containerDir, onExtractFileListener);
            } else {
                Log.d("Extraction", "Using downloaded file for container_pattern_gamenative: " + componentFile.getAbsolutePath());
                result = TarCompressorUtils.extract(TarCompressorUtils.Type.ZSTD, componentFile, containerDir, onExtractFileListener);
            }

            if (result) {
                try {
                    JSONObject commonDlls = new JSONObject(FileUtils.readString(context, "common_dlls.json"));
                    extractCommonDlls("x86_64-windows", "system32", commonDlls, containerDir, onExtractFileListener);
                    extractCommonDlls("i386-windows", "syswow64", commonDlls, containerDir, onExtractFileListener);
                }
                catch (JSONException e) {
                    return false;
                }
            }

            return result;
        }
        else {
            try {
                JSONObject commonDlls = new JSONObject(FileUtils.readString(context, "common_dlls.json"));
                deleteCommonDlls("system32", commonDlls, containerDir);
                deleteCommonDlls("syswow64", commonDlls, containerDir);
            }
            catch (JSONException e) {
                return false;
            }
            String containerPatternId = wineVersion + "_container_pattern";
            String containerPattern = containerPatternId + ".tzst";
            Log.d("Extraction", "extracting " + containerPattern);
            boolean result = false;

            try {
                File componentFile = ContainerFilesDownloaderKt.ensureContainerFileAvailableBlocking(context, containerPatternId, new ProgressCallback() {
                    @Override
                    public void onProgress(float progress) {
                        Log.d("Extraction", "Downloading " + containerPatternId + ": " + (int)(progress * 100) + "%");
                    }
                });

                if (componentFile == null) {
                    Log.d("Extraction", "Using bundled asset for " + containerPatternId);
                    result = TarCompressorUtils.extract(TarCompressorUtils.Type.ZSTD, context, containerPattern, containerDir, onExtractFileListener);
                } else {
                    Log.d("Extraction", "Using downloaded file for " + containerPatternId + ": " + componentFile.getAbsolutePath());
                    result = TarCompressorUtils.extract(TarCompressorUtils.Type.ZSTD, componentFile, containerDir, onExtractFileListener);
                }
            } catch (Exception e) {
                Log.w("Extraction", "Failed to download/extract " + containerPatternId + ": " + e.getMessage() + ", trying prefix pack");
            }

            if (!result) {
                result = extractPrefixPack(wineInfo.path, containerDir);
            }

            if (result) {
                try {
                    if (wineInfo.isArm64EC())
                        extractCommonDlls(wineInfo, "aarch64-windows", "system32", containerDir, onExtractFileListener); // arm64ec only
                    else
                        extractCommonDlls(wineInfo, "x86_64-windows", "system32", containerDir, onExtractFileListener);

                    extractCommonDlls(wineInfo, "i386-windows", "syswow64", containerDir, onExtractFileListener);
                }
                catch (JSONException e) {
                    return false;
                }
            }

            return result;
        }
    }
}
