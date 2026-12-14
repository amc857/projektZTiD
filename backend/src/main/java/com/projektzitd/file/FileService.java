package com.projektzitd.file;

import com.projektzitd.user.User;
import com.projektzitd.user.UserRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.nio.file.*;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

@Service
@RequiredArgsConstructor
public class FileService {

    @Value("${app.upload.dir}")
    private String uploadDir;

    private final FileRepository fileRepository;
    private final UserRepository userRepository;

    // ── Upload ────────────────────────────────────────────────────────────────

    @Transactional
    public FileEntity upload(String ownerUsername, MultipartFile multipartFile) throws IOException {
        if (multipartFile == null) {
            throw new IllegalArgumentException("Brak pliku do wgrania");
        }
        User owner = getUser(ownerUsername);
        String cleanName = sanitizeName(multipartFile.getOriginalFilename());

        // Store with random UUID name to prevent path traversal / filename collisions
        String storageName = UUID.randomUUID() + "_" + cleanName;
        Path dest = Paths.get(uploadDir).resolve(storageName).toAbsolutePath().normalize();

        // Ensure destination is inside upload directory (path traversal guard)
        if (!dest.startsWith(Paths.get(uploadDir).toAbsolutePath().normalize())) {
            throw new SecurityException("Invalid file path");
        }

        Files.createDirectories(dest.getParent());
        multipartFile.transferTo(dest);

        FileEntity entity = new FileEntity();
        entity.setOwner(owner);
        entity.setOriginalName(cleanName);
        entity.setStoragePath(storageName);
        return fileRepository.save(entity);
    }

    // ── List ──────────────────────────────────────────────────────────────────

    public List<FileEntity> listAccessible(String username) {
        User user = getUser(username);
        if (isAdmin(user)) {
            return fileRepository.findAll(); // Admin widzi wszystkie pliki
        }
        return fileRepository.findAccessibleByUser(user, username).stream()
                .filter(f -> f.getOwner().getUsername().equals(username) || isSharedWith(f, username))
                .toList();
    }

    public List<FileEntity> listAll() {
        return fileRepository.findAll();
    }

    /** Pliki, których właścicielem jest dany użytkownik (panel admina). */
    public List<FileEntity> listOwnedBy(String username) {
        User user = userRepository.findByUsername(username)
                .orElseThrow(() -> new IllegalArgumentException("Nie znaleziono użytkownika: " + username));
        return fileRepository.findByOwner(user);
    }

    // ── Download ──────────────────────────────────────────────────────────────

    public Path resolveForDownload(String username, Long fileId) {
        User user = getUser(username);
        FileEntity file = fileRepository.findById(fileId)
                .orElseThrow(() -> new IllegalArgumentException("File not found"));

        // Admin może pobrać każdy plik; zwykły user tylko swój lub udostępniony
        if (!isAdmin(user)
                && !file.getOwner().getUsername().equals(username)
                && !isSharedWith(file, username)) {
            throw new org.springframework.security.access.AccessDeniedException("Access denied");
        }

        Path path = Paths.get(uploadDir).resolve(file.getStoragePath()).toAbsolutePath().normalize();
        if (!Files.exists(path) || !Files.isRegularFile(path)) {
            throw new IllegalArgumentException("Plik nie istnieje na serwerze");
        }
        return path;
    }

    public FileEntity getMeta(Long fileId) {
        return fileRepository.findById(fileId)
                .orElseThrow(() -> new IllegalArgumentException("File not found"));
    }

    // ── Share ─────────────────────────────────────────────────────────────────

    @Transactional
    public void share(String ownerUsername, Long fileId, String targetUsername) {
        FileEntity file = fileRepository.findById(fileId)
                .orElseThrow(() -> new IllegalArgumentException("File not found"));

        if (!file.getOwner().getUsername().equals(ownerUsername)) {
            throw new org.springframework.security.access.AccessDeniedException("Only the owner can share a file");
        }

        if (targetUsername == null || targetUsername.isBlank()) {
            throw new IllegalArgumentException("Nazwa użytkownika docelowego jest wymagana");
        }
        String target = targetUsername.trim();
        if (ownerUsername.equals(target)) {
            throw new IllegalArgumentException("Nie można udostępnić pliku samemu sobie");
        }

        // Ensure target user exists
        userRepository.findByUsername(target)
                .orElseThrow(() -> new IllegalArgumentException("Użytkownik docelowy nie istnieje"));

        if (!isSharedWith(file, target)) {
            String current = file.getSharedWith() == null ? "" : file.getSharedWith();
            String updated = current.isBlank()
                    ? target
                    : current + "," + target;
            file.setSharedWith(updated);
            fileRepository.save(file);
        }
    }

    // ── Delete ────────────────────────────────────────────────────────────────

    @Transactional
    public void delete(String username, Long fileId) throws IOException {
        User user = getUser(username);
        FileEntity file = fileRepository.findById(fileId)
                .orElseThrow(() -> new IllegalArgumentException("File not found"));

        // Tylko właściciel LUB Admin może usunąć plik
        if (!isAdmin(user) && !file.getOwner().getUsername().equals(username)) {
            throw new org.springframework.security.access.AccessDeniedException("Only owner or ADMIN can delete this file");
        }

        Path filePath = Paths.get(uploadDir).resolve(file.getStoragePath()).toAbsolutePath().normalize();
        Files.deleteIfExists(filePath);
        fileRepository.delete(file);
    }


    @Transactional
    public void renameFile(Long id, String newName, String requester, boolean isAdmin) {
        FileEntity file = fileRepository.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("Nie znaleziono pliku"));

        // Porównujemy nazwę właściciela (wcześniej porównywano obiekt User ze Stringiem -> zawsze false)
        if (!isAdmin && !file.getOwner().getUsername().equals(requester)) {
            throw new org.springframework.security.access.AccessDeniedException("Brak uprawnień do zmiany nazwy pliku");
        }

        if (newName == null || newName.contains("/") || newName.contains("\\")) {
            throw new IllegalArgumentException("Nazwa pliku nie może zawierać ukośników");
        }
        String cleanName = sanitizeName(newName);
        file.setOriginalName(cleanName);
        fileRepository.save(file);
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private boolean isSharedWith(FileEntity file, String username) {
        if (file.getSharedWith() == null || file.getSharedWith().isBlank()) {
            return false;
        }
        return Arrays.asList(file.getSharedWith().split(",")).contains(username);
    }

    private User getUser(String username) {
        return userRepository.findByUsername(username)
                .orElseThrow(() -> new UsernameNotFoundException("User not found: " + username));
    }

    /** Strip directory paths and unsafe characters, then enforce 1..255 length. */
    private String sanitizeName(String rawName) {
        if (rawName == null) {
            throw new IllegalArgumentException("Nazwa pliku nie może być pusta");
        }
        int slash = Math.max(rawName.lastIndexOf('/'), rawName.lastIndexOf('\\'));
        String base = slash >= 0 ? rawName.substring(slash + 1) : rawName;
        String clean = base.replaceAll("[/\\\\:*?\"<>|\\r\\n\\x00]", "_").trim();
        if (clean.isEmpty() || clean.equals(".") || clean.equals("..")) {
            throw new IllegalArgumentException("Nieprawidłowa nazwa pliku");
        }
        if (clean.length() > 255) {
            throw new IllegalArgumentException("Nazwa pliku może mieć maksymalnie 255 znaków");
        }
        return clean;
    }

    private boolean isAdmin(User user) {
        return "ROLE_ADMIN".equals(user.getRole());
    }

}
