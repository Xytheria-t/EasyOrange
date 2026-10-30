package com.cartethyia.easyorange.user.adapter.inbound.web.dto.response;

import com.cartethyia.easyorange.common.constant.CommonConstant;
import com.cartethyia.easyorange.user.domain.enums.UserType;
import com.fasterxml.jackson.annotation.JsonFormat;
import java.time.LocalDateTime;
import lombok.Builder;

@Builder
public record UserProfileResponse(
        String userId,
        String username,
        String nickname,
        String email,
        String phone,
        String realName,
        String status,
        String statusDesc,
        String gender,
        UserType userType,
        String avatar,

        @JsonFormat(pattern = CommonConstant.DATETIME_FORMAT, timezone = "GMT+8")
        LocalDateTime createTime,

        @JsonFormat(pattern = CommonConstant.DATETIME_FORMAT, timezone = "GMT+8")
        LocalDateTime updateTime) {}
