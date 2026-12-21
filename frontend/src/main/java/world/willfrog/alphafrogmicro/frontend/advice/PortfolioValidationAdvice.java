package world.willfrog.alphafrogmicro.frontend.advice;

import jakarta.validation.ConstraintViolationException;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import world.willfrog.alphafrogmicro.common.dto.ResponseCode;
import world.willfrog.alphafrogmicro.common.dto.ResponseWrapper;

@RestControllerAdvice(basePackages = "world.willfrog.alphafrogmicro.frontend.controller.portfolio")
public class PortfolioValidationAdvice {

    @ExceptionHandler({
            MethodArgumentNotValidException.class,
            ConstraintViolationException.class,
            MissingServletRequestParameterException.class
    })
    public ResponseWrapper<Void> handleValidations(Exception ex) {
        return ResponseWrapper.error(ResponseCode.PARAM_ERROR, "参数格式错误");
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseWrapper<Void> handleUnreadable(HttpMessageNotReadableException ex) {
        return ResponseWrapper.error(ResponseCode.PARAM_ERROR, "参数格式错误");
    }
}
