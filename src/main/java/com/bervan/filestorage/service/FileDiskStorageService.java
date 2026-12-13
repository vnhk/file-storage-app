package com.bervan.filestorage.service;

import com.bervan.filestorage.model.FileUploadException;
import com.bervan.filestorage.model.Metadata;
import com.bervan.common.user.User;
import com.bervan.common.user.UserRepository;
import com.bervan.logging.JsonLogger;
import jakarta.annotation.PostConstruct;
import org.apache.commons.io.FilenameUtils;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.*;
import java.util.stream.Collectors;
import java.util.stream.Stream;

@Service
public class FileDiskStorageService {
    private final JsonLogger log = JsonLogger.getLogger(getClass(), "file-storage");

    @Value("${file.service.storage.folders}")
    private List<String> FOLDERS;

    @Value("${file.service.folder.automapping}")
    private String autoMappingStr;
    private Map<String, List<String>> autoMapping;

    @Value("${file.service.storage.folders.mapping}")
    private String folderMappingStr;
    private Map<String, String> folderMapping;

    @Value("${global-tmp-dir.file-storage-relative-path}")
    private String GLOBAL_TMP_DIR;

    private final UserRepository userRepository;

    public FileDiskStorageService(UserRepository userRepository) {
        this.userRepository = userRepository;
    }

    @PostConstruct
    public void init() {
        if (!FOLDERS.contains("main")) {
            throw new RuntimeException("Folder 'main' is required");
        }

        log.info("Folders: " + FOLDERS);

        // documents:/Documents/*;/Files/Documents/*,school:/School/*;/Files/School/*
        autoMapping = new HashMap<>();

        String[] folderMappings = autoMappingStr.split(",");
        for (String folderMapping : folderMappings) {
            String[] parts = folderMapping.split(":", 2);
            if (parts.length == 2) {
                String folderName = parts[0].trim();
                String[] patterns = parts[1].split(";");

                log.info("Auto mapping: " + folderName + " -> " + Arrays.toString(patterns));

                List<String> patternList = Arrays.stream(patterns)
                        .map(String::trim)
                        .collect(Collectors.toList());

                autoMapping.put(folderName, patternList);
            }
        }
        //example file.service.storage.folders.mapping=main:./storage/main,backup:./storage/backup,movies:/mnt/movies,temp:./tmp
        folderMapping = new HashMap<>();
        String[] folderMappings2 = folderMappingStr.split(",");
        for (String folderMapping2 : folderMappings2) {
            String[] parts = folderMapping2.split(":", 2);
            if (parts.length == 2) {
                String folderName = parts[0].trim();
                String path = parts[1].trim();
                folderMapping.put(folderName, path);
                log.info("Folder mapping: " + folderName + " -> " + path);
            }
        }

    }

    public String store(MultipartFile file, String path, String fileName) {
        return store(file, path, fileName, getCurrentUsername());
    }

    public String store(MultipartFile file, String path, String fileName, String username) {
        Path destinationDirectory = getUserDirectory(path, username);
        log.info("Saving on a disk: {} in logical path: {} for owner: {}", fileName, path, username);
        Path destination = destinationDirectory.resolve(fileName).normalize();
        ensureInside(destinationDirectory, destination);
        boolean created = false;
        try {
            Files.createDirectories(destinationDirectory);
            try (OutputStream output = Files.newOutputStream(destination, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
                created = true;
                try (InputStream input = file.getInputStream()) {
                    input.transferTo(output);
                }
            }
            log.info("Saved on a disk {} for owner {} at {}", fileName, username, destination);
        } catch (IOException | RuntimeException e) {
            if (created) {
                try {
                    Files.deleteIfExists(destination);
                } catch (IOException cleanupError) {
                    e.addSuppressed(cleanupError);
                    log.error("Failed to clean up incomplete file {}", destination, cleanupError);
                }
            }
            log.error("Failed to store file at {}", destination, e);
            if (e instanceof RuntimeException runtimeException) {
                throw runtimeException;
            }
            throw new FileUploadException(e.getMessage());
        }
        return fileName;
    }

    public String storeTmp(MultipartFile file, String fileName) {
        Path storageBase = Paths.get(getStorageFolderPath(GLOBAL_TMP_DIR)).toAbsolutePath().normalize();
        Path destinationDirectory = storageBase.resolve(getSafeRelativePath(GLOBAL_TMP_DIR)).normalize();
        ensureInside(storageBase, destinationDirectory);
        log.info("Saving tmp {}", fileName);
        try {
            Files.createDirectories(destinationDirectory);
            fileName = getAvailableFileName(destinationDirectory, fileName);
            Path destination = destinationDirectory.resolve(fileName);
            ensureInside(destinationDirectory, destination);
            file.transferTo(destination);
            log.info("Saved tmp {} at {}", fileName, destination);
        } catch (IOException e) {
            log.error("Failed to store tmp file", e);
            throw new FileUploadException(e.getMessage());
        }
        return fileName;
    }

    public List<Metadata> getAllFilesInFolder(String directory) {
        return getAllFilesInFolder(directory, getCurrentUsername());
    }

    public List<Metadata> getAllFilesInFolder(String directory, String username) {
        List<Metadata> fileInfos = new ArrayList<>();
        Path relativeDirectory = getSafeRelativePath(directory);
        for (String FOLDER : FOLDERS) {
            try {
                String path = folderMapping.get(FOLDER);
                Path configuredRoot = Paths.get(path).toAbsolutePath().normalize();
                Path root = getUserRoot(configuredRoot, username);
                if (!Files.isDirectory(root) || !Files.isReadable(root)) {
                    throw new IOException("Storage root is unavailable: " + root);
                }
                Path selected = root.resolve(relativeDirectory).normalize();
                if (!selected.startsWith(root)) {
                    throw new IOException("Directory is outside the storage root");
                }
                if (Files.exists(selected)) {
                    if (!Files.isDirectory(selected)) {
                        throw new IOException("Not a directory: " + selected);
                    }
                    scanDirectory(selected.toFile(), fileInfos, root.toString());
                }
            } catch (IOException e) {
                throw new RuntimeException(e);
            }

        }

        return fileInfos;
    }

    private String getStorageFolderPath(String path) {
        String folderNameBasedOnRules = null;
        for (Map.Entry<String, List<String>> mappings : autoMapping.entrySet()) {
            String folderName = mappings.getKey();
            List<String> patterns = mappings.getValue();

            for (String pattern : patterns) {
                if (matchesPattern(path, pattern)) {
                    folderNameBasedOnRules = folderName;
                    break;
                }
            }
        }

        if (folderNameBasedOnRules == null) {
            folderNameBasedOnRules = "main";
        }

        return folderMapping.get(folderNameBasedOnRules);
    }

    private Path getUserDirectory(String logicalPath, String username) {
        Path configuredRoot = Paths.get(getStorageFolderPath(logicalPath)).toAbsolutePath().normalize();
        Path userRoot = getUserRoot(configuredRoot, username);
        Path result = userRoot.resolve(getSafeRelativePath(logicalPath)).normalize();
        ensureInside(userRoot, result);
        return result;
    }

    private Path getUserRoot(Path configuredRoot, String username) {
        if (username == null || username.isBlank() || username.equals(".") || username.equals("..")
                || username.contains("/") || username.contains("\\")) {
            throw new IllegalArgumentException("Invalid storage owner username");
        }
        Path userRoot = configuredRoot.resolve(username).normalize();
        ensureInside(configuredRoot, userRoot);
        return userRoot;
    }

    private Path getSafeRelativePath(String path) {
        String normalized = path == null ? "" : path.replace('\\', '/').trim();
        while (normalized.startsWith("/")) normalized = normalized.substring(1);
        Path relative = Paths.get(normalized).normalize();
        if (relative.isAbsolute() || relative.startsWith("..")) {
            throw new IllegalArgumentException("Storage path must remain inside the user's root");
        }
        return relative;
    }

    private void ensureInside(Path root, Path target) {
        if (!target.toAbsolutePath().normalize().startsWith(root.toAbsolutePath().normalize())) {
            throw new IllegalArgumentException("Storage path is outside the user's root");
        }
    }

    private String getCurrentUsername() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication != null && authentication.getPrincipal() instanceof User user) {
            return user.getUsername();
        }
        if (userRepository != null) {
            List<User> activeUsers = userRepository.findByLockedAccountFalseAndDeletedFalse();
            if (activeUsers.size() == 1) {
                return activeUsers.get(0).getUsername();
            }
            if (activeUsers.size() > 1) {
                throw new IllegalStateException("Cannot infer a storage owner when multiple active users exist");
            }
        }
        throw new IllegalStateException("Authenticated file storage owner is required");
    }

    private boolean matchesPattern(String path, String pattern) {
        // (ex. "/Movies/*")
        if (pattern.endsWith("/*")) {
            String basePattern = pattern.substring(0, pattern.length() - 2);
            return path.startsWith(basePattern);
        }

        // (ex. "*/Videos")
        if (pattern.startsWith("*/")) {
            String endPattern = pattern.substring(2);
            return path.endsWith(endPattern);
        }

        // (ex. "/Movies/*/HD")
        if (pattern.contains("*")) {
            String regex = pattern.replace("*", ".*");
            return path.matches(regex);
        }

        // exact match
        return path.equals(pattern);
    }

    private void scanDirectory(File fileParent, List<Metadata> fileInfos, final String PATH_MAPPING) throws IOException {
        Set<String> addedMetadata = new HashSet<>();
        try (Stream<Path> paths = Files.walk(Paths.get(fileParent.getAbsolutePath()))) {
            Set<Path> collect = paths.filter(path -> !path.toAbsolutePath()
                            .equals(fileParent.toPath().toAbsolutePath()))
                    .collect(Collectors.toSet());
            for (Path path : collect) {
                File file = path.toFile();
                BasicFileAttributes attr = Files.readAttributes(path, BasicFileAttributes.class);

                FileTime creationTime = attr.creationTime();
                if (creationTime == null) {
                    creationTime = attr.lastModifiedTime();
                }
                LocalDateTime creationDateTime = LocalDateTime.ofInstant(creationTime.toInstant(), ZoneId.systemDefault());

                String absolutePathThatHaveToBeSavedInMetadata = getAbsolutePathThatHaveToBeSavedInMetadata(file, PATH_MAPPING);
                String key = absolutePathThatHaveToBeSavedInMetadata + "|" + file.getName();
                if (addedMetadata.contains(key)) {
                    continue;
                }
                addedMetadata.add(key);

                Metadata metadata;
                if (file.isDirectory()) {
                    metadata = new Metadata(absolutePathThatHaveToBeSavedInMetadata, file.getName(), null, creationDateTime, true);
                    fileInfos.add(metadata);
                } else {
                    metadata = new Metadata(absolutePathThatHaveToBeSavedInMetadata, file.getName(), FilenameUtils.getExtension(file.getName()), creationDateTime, false);
                    fileInfos.add(metadata);
                }
                metadata.setModificationDate(LocalDateTime.ofInstant(attr.lastModifiedTime().toInstant(), ZoneId.systemDefault()));
                if (!metadata.isDirectory()) {
                    metadata.setFileSize(attr.size());
                }
            }
        }
    }

    private String getAbsolutePathThatHaveToBeSavedInMetadata(File file, final String PATH_MAPPING) {
        Path root = Paths.get(PATH_MAPPING).toAbsolutePath().normalize();
        Path parent = file.toPath().toAbsolutePath().normalize().getParent();
        if (parent == null || !parent.startsWith(root)) {
            throw new IllegalArgumentException("File is outside the storage root: " + file);
        }
        String relativeParent = root.relativize(parent).toString().replace('\\', '/');
        String absolutePath = relativeParent.isEmpty() ? "/" : "/" + relativeParent + "/";
        return absolutePath;
    }


    public Path getFile(String path) {
        return getFile(path, getCurrentUsername());
    }

    public Path getFile(String path, String username) {
        return getUserDirectory(path, username);
    }

    public boolean exists(String path, String username) {
        return Files.exists(getFile(path, username), LinkOption.NOFOLLOW_LINKS);
    }

    public Path getTmpFile(String filename) {
        File file = new File(getDestination(filename, GLOBAL_TMP_DIR));
        return file.toPath();
    }

    public boolean isTmpFile(String fileName) {
        return new File(getDestination(fileName, GLOBAL_TMP_DIR)).exists();
    }

    private String getDestination(String filename, String path) {
        String FOLDER;
        if (path == null || path.isBlank()) {
            FOLDER = getStorageFolderPath(filename);
        } else {
            FOLDER = getStorageFolderPath(path);
        }

        return FOLDER + path + File.separator + filename;
    }

    private String getAvailableFileName(Path directory, String fileName) {
        Path requested = Paths.get(fileName);
        if (requested.isAbsolute() || requested.getNameCount() != 1 || fileName.equals(".") || fileName.equals("..")) {
            throw new IllegalArgumentException("Invalid filename");
        }
        String extension = FilenameUtils.getExtension(fileName);
        String tempFileName = fileName;
        boolean fileExist = Files.exists(directory.resolve(fileName), LinkOption.NOFOLLOW_LINKS);
        int i = 1;
        while (fileExist) {
            String base = extension.isEmpty() ? fileName : fileName.substring(0, fileName.length() - extension.length() - 1);
            tempFileName = base + "(" + i++ + ")" + (extension.isEmpty() ? "" : "." + extension);
            fileExist = Files.exists(directory.resolve(tempFileName), LinkOption.NOFOLLOW_LINKS);
        }

        return tempFileName;
    }

    public void delete(String path, String filename) {
        delete(path, filename, getCurrentUsername());
    }

    public void delete(String path, String filename, String username) {
        if (filename == null || filename.isBlank() || ".".equals(filename) || "..".equals(filename) || "/".equals(filename)) {
            log.error("SAFETY GUARD: Refusing to delete with invalid filename: '{}' at path: '{}'", filename, path);
            throw new IllegalArgumentException("Refusing to delete with invalid filename: " + filename);
        }
        Path rootStorage = getUserRoot(Paths.get(getStorageFolderPath(path)).toAbsolutePath().normalize(), username);
        Path targetPath = getUserDirectory(path, username).resolve(filename).normalize();
        Path normalizedTarget = targetPath.toAbsolutePath().normalize();

        ensureInside(rootStorage, normalizedTarget);
        if (normalizedTarget.equals(rootStorage) || normalizedTarget.getNameCount() <= rootStorage.getNameCount()) {
            log.error("SAFETY GUARD: Refusing to delete storage root or parent directory: '{}'", normalizedTarget);
            throw new IllegalArgumentException("Refusing to delete storage root or parent directory: " + normalizedTarget);
        }

        try {
            if (!Files.exists(normalizedTarget)) {
                log.info("File or directory already does not exist on disk: {}", normalizedTarget);
                return;
            }
            Files.walkFileTree(normalizedTarget, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                    Files.delete(file);
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult postVisitDirectory(Path dir, IOException exc) throws IOException {
                    Files.delete(dir);
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException e) {
            log.warn("Cannot delete! " + e.getMessage());
            throw new RuntimeException(e);
        }
    }


//    public Path doBackup() throws IOException, InterruptedException {
//        String BACKUP_FOLDER = "";
//        if (!FOLDERS.contains("backup")) {
//            BACKUP_FOLDER = folderMapping.get("main");
//        } else {
//            BACKUP_FOLDER = folderMapping.get("backup");
//        }
//
//        if (!BACKUP_FOLDER.endsWith(File.separator)) {
//            BACKUP_FOLDER += File.separator;
//        }
//
//        String BACKUP_FILE = BACKUP_FOLDER + "backup.zip";
//        String[] env = {"PATH=/bin:/usr/bin/"};
//        deleteOldBackup(env, BACKUP_FILE);
//        createZip(env, BACKUP_FOLDER, BACKUP_FILE);
//
//        File file = new File(BACKUP_FILE);
//
//        return Paths.get(getAbsolutePathThatHaveToBeSavedInMetadata(file, BACKUP_FOLDER));
//    }

//    private void deleteOldBackup(String[] env, String BACKUP_FILE) throws IOException, InterruptedException {
//        String cmd = "rm " + BACKUP_FILE;
//        Process process = Runtime.getRuntime().exec(cmd, env);
//        process.waitFor();
//    }
//
//    private void createZip(String[] env, String STORAGE_FOLDER, String BACKUP_FILE) throws IOException, InterruptedException {
//        String FOLDER = getStorageFolderPath(STORAGE_FOLDER);
//        Thread.sleep(15000);
//        String cmd = "zip -r " + BACKUP_FILE + " " + FOLDER;
//        Process process = Runtime.getRuntime().exec(cmd, env);
//        process.waitFor();
//    }

    public void renameFile(Path source, String newName) {
        renameFile(source, newName, getCurrentUsername());
    }

    public void renameFile(Path source, String newName, String username) {
        Path requestedName = Paths.get(newName);
        if (requestedName.isAbsolute() || requestedName.getNameCount() != 1
                || ".".equals(newName) || "..".equals(newName)) {
            throw new IllegalArgumentException("Invalid filename");
        }
        try {
            Path normalizedSource = source.toAbsolutePath().normalize();
            boolean insideUserRoot = FOLDERS.stream()
                    .map(folderMapping::get)
                    .filter(Objects::nonNull)
                    .map(folder -> getUserRoot(Paths.get(folder).toAbsolutePath().normalize(), username))
                    .anyMatch(normalizedSource::startsWith);
            if (!insideUserRoot) {
                throw new IllegalArgumentException("Rename source is outside the storage owner's root");
            }
            Path target = source.resolveSibling(newName);
            ensureInside(normalizedSource.getParent(), target);
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
            log.info("Renamed: " + source + " -> " + target);
        } catch (IOException e) {
            log.error("Failed to rename: " + source + " to " + newName, e);
            throw new RuntimeException("Failed to rename file", e);
        }
    }

    public void overwriteFile(Path filePath, byte[] content) {
        try {
            Files.write(filePath, content);
            log.info("File overwritten: " + filePath);
        } catch (IOException e) {
            log.error("Failed to overwrite file: " + filePath, e);
            throw new RuntimeException("Failed to overwrite file", e);
        }
    }

    public void copyFile(Path source, Path destination) {
        try {
            if (Files.isDirectory(source)) {
                Files.walkFileTree(source, new SimpleFileVisitor<>() {
                    @Override
                    public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
                        Path targetDir = destination.resolve(source.relativize(dir));
                        Files.createDirectories(targetDir);
                        return FileVisitResult.CONTINUE;
                    }

                    @Override
                    public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                        Files.copy(file, destination.resolve(source.relativize(file)), StandardCopyOption.REPLACE_EXISTING);
                        return FileVisitResult.CONTINUE;
                    }
                });
            } else {
                Files.createDirectories(destination.getParent());
                Files.copy(source, destination, StandardCopyOption.REPLACE_EXISTING);
            }
            log.info("Copied: " + source + " -> " + destination);
        } catch (IOException e) {
            log.error("Failed to copy: " + source + " -> " + destination, e);
            throw new RuntimeException("Failed to copy file", e);
        }
    }

    public void moveFile(Path source, Path destination) {
        moveFile(source, destination, getCurrentUsername());
    }

    public void moveFile(Path source, Path destination, String username) {
        try {
            if (Files.isDirectory(source)) {
                // Copy then delete for cross-filesystem moves
                copyFile(source, destination);
                Path normalizedSource = source.toAbsolutePath().normalize();
                boolean insideUserRoot = FOLDERS.stream()
                        .map(folderMapping::get)
                        .filter(Objects::nonNull)
                        .map(folder -> getUserRoot(Paths.get(folder).toAbsolutePath().normalize(), username))
                        .anyMatch(normalizedSource::startsWith);
                if (!insideUserRoot) {
                    throw new IllegalArgumentException("Move source is outside the storage owner's root");
                }
                Files.walkFileTree(normalizedSource, new SimpleFileVisitor<>() {
                    @Override
                    public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                        Files.delete(file);
                        return FileVisitResult.CONTINUE;
                    }

                    @Override
                    public FileVisitResult postVisitDirectory(Path dir, IOException exc) throws IOException {
                        Files.delete(dir);
                        return FileVisitResult.CONTINUE;
                    }
                });
            } else {
                Files.createDirectories(destination.getParent());
                Files.move(source, destination, StandardCopyOption.REPLACE_EXISTING);
            }
            log.info("Moved: " + source + " -> " + destination);
        } catch (IOException e) {
            log.error("Failed to move: " + source + " -> " + destination, e);
            throw new RuntimeException("Failed to move file", e);
        }
    }

    public void createEmptyDirectory(String path, String value) {
        createEmptyDirectory(path, value, getCurrentUsername());
    }

    public void createEmptyDirectory(String path, String value, String username) {
        Path requestedName = Paths.get(value);
        if (requestedName.isAbsolute() || requestedName.getNameCount() != 1 || value.equals(".") || value.equals("..")) {
            throw new IllegalArgumentException("Invalid directory name");
        }
        Path parent = getUserDirectory(path, username);
        Path directory = parent.resolve(value).normalize();
        Path userRoot = getUserRoot(Paths.get(getStorageFolderPath(path)).toAbsolutePath().normalize(), username);
        ensureInside(userRoot, directory);
        try {
            Files.createDirectories(directory);
        } catch (IOException e) {
            throw new RuntimeException("Failed to create directory", e);
        }
    }
}
