package com.cc01cc.p.xihe.cp.policy;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import java.util.List;

@Service
public class PrincipalGrantAdminService {
    public static final String RETIRED_CODE = "PRINCIPAL_GRANTS_RETIRED";
    public static final String RETIRED_DETAIL =
            "The principal-grants write surface was retired by the PLAN-0610 access-role migration "
                    + "(V88). Use access-role bindings instead; this route is removed in the W3 batch.";
    public record AtomInput(String actionClass, String resource) {}
    public record AtomView(String actionClass, String resource) {}
    public record GrantView(String userId, String username, List<AtomView> grants) {}
    public record GrantMutation(String userId, String username, List<AtomView> grants,
                                boolean changed) {}
    public GrantView read(String username) {
        throw retired();
    }
    public GrantMutation patch(String actorUserId, String username,
                               List<AtomInput> add, List<AtomInput> remove) {
        throw retired();
    }
    public static boolean mentionsConstraint(Throwable error) {
        return mentionsConstraint(error, "uq_grants_direct_subject");
    }
    public static boolean mentionsConstraint(Throwable error, String constraint) {
        Throwable current = error;
        while (current != null) {
            String message = current.getMessage();
            if (message != null && message.contains(constraint)) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }
    private static CpApiException retired() {
        return new CpApiException(HttpStatus.GONE, RETIRED_CODE, RETIRED_DETAIL);
    }
}
