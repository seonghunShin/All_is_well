package com.alliswell.auth;

import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/admin")
class AdminController {
    private final AdminMembers members;

    AdminController(AdminMembers members) {
        this.members = members;
    }

    @GetMapping("/stats")
    AdminMembers.Stats stats(HttpServletRequest request) {
        return members.stats(account(request));
    }

    @GetMapping("/users")
    AdminMembers.MemberPage users(@RequestParam(name = "q", defaultValue = "") String query,
                                  @RequestParam(defaultValue = "1") int page,
                                  @RequestParam(defaultValue = "20") int pageSize,
                                  HttpServletRequest request) {
        return members.list(account(request), query, page, pageSize);
    }

    @PatchMapping("/users/{id}")
    Map<String, AdminMembers.Member> update(@PathVariable String id, @RequestBody MemberUpdate update,
                                            HttpServletRequest request) {
        return Map.of("user", members.update(account(request), id, update.role(), update.status()));
    }

    @DeleteMapping("/users/{id}")
    Map<String, Boolean> delete(@PathVariable String id, HttpServletRequest request) {
        members.delete(account(request), id);
        return Map.of("ok", true);
    }

    private static AccountSession.Account account(HttpServletRequest request) {
        return AccountSession.requireAccount(request.getSession(false));
    }

    @ExceptionHandler(ResponseStatusException.class)
    ResponseEntity<Map<String, String>> adminError(ResponseStatusException error) {
        String code = switch (error.getStatusCode().value()) {
            case 401 -> "UNAUTHORIZED";
            case 403 -> "FORBIDDEN";
            case 404 -> "MEMBER_NOT_FOUND";
            default -> "INVALID_ADMIN_REQUEST";
        };
        return ResponseEntity.status(error.getStatusCode())
                .body(Map.of("error", error.getReason(), "code", code));
    }

    @ExceptionHandler({HttpMessageNotReadableException.class, MethodArgumentTypeMismatchException.class})
    ResponseEntity<Map<String, String>> invalidRequest() {
        return adminError(new ResponseStatusException(HttpStatus.BAD_REQUEST, "회원 관리 요청을 확인해 주세요."));
    }

    record MemberUpdate(String role, String status) {
    }
}
