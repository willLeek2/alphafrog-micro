package world.willfrog.alphafrogmicro.frontend.service;

import java.util.List;

/**
 * 参数定义校验未通过时抛出的异常，携带全部校验错误。
 */
public class FetchParamValidationException extends RuntimeException {

    private final List<FetchParamValidationError> errors;

    public FetchParamValidationException(List<FetchParamValidationError> errors) {
        super(joinMessages(errors));
        this.errors = errors == null ? List.of() : List.copyOf(errors);
    }

    public List<FetchParamValidationError> getErrors() {
        return errors;
    }

    private static String joinMessages(List<FetchParamValidationError> errors) {
        if (errors == null || errors.isEmpty()) {
            return "参数校验失败";
        }
        StringBuilder sb = new StringBuilder();
        int limit = Math.min(errors.size(), 20);
        for (int i = 0; i < limit; i++) {
            if (i > 0) {
                sb.append("；");
            }
            sb.append(errors.get(i).message());
        }
        if (errors.size() > limit) {
            sb.append("；……共 ").append(errors.size()).append(" 条错误");
        }
        return sb.toString();
    }

    /** 把全部错误拼成一行错误说明（用于统一错误体里的 error 字段）。 */
    public static String joinMessagesStatic(List<FetchParamValidationError> errors) {
        return joinMessages(errors);
    }
}
