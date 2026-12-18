package com.zhiguang.profile.service;
import com.zhiguang.common.exception.BusinessException;
import com.zhiguang.common.exception.ErrorCode;
import com.zhiguang.profile.api.dto.ProfilePatchRequest;
import com.zhiguang.profile.api.dto.ProfileResponse;
import com.zhiguang.user.domain.User;
import com.zhiguang.user.mapper.UserMapper;
import com.zhiguang.user.service.UserService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class ProfileServiceImpl {
    private final UserMapper userMapper;
    private final UserService userService;

    /**
     * 更新个人资料（支持部分字段更新）。
     *
     * <p>更新流程：</p>
     * <ul>
     *   <li>校验用户存在</li>
     *   <li>校验至少提供一个待更新字段</li>
     *   <li>若提交知光号（zgId），校验唯一性</li>
     *   <li>构造 patch 对象并执行更新</li>
     *   <li>重新查询并返回更新后的快照</li>
     * </ul>
     *
     * @param userId 当前登录用户 ID
     * @param req patch 请求（字段可空，非空字段会被更新）
     * @return 更新后的个人资料响应
     */

    @Transactional
    public ProfileResponse updateProfile(long userId, ProfilePatchRequest req) {
        User currentUser = userService.findById(userId).orElseThrow(()->new BusinessException(ErrorCode.IDENTIFIER_NOT_FOUND, "用户不存在"));
        // 因为是 patch可选字段提交，所以没有要求所有字段必须非空，需要判断是否所有字段为空
        // 至少要提交一个字段，否则属于无效请求
        boolean hasAnyField = req.nickname() != null || req.bio() != null || req.gender() != null
                || req.birthday() != null || req.zgId() != null || req.school() != null
                || req.tagJson() != null;
        if (!hasAnyField) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "未提交任何更新字段");
        }
        // 知光号唯一性校验
        if (req.zgId() != null && !req.zgId().isBlank()) {
            // 判断个人资料是否存在
            boolean exists = userMapper.existsByZgIdExceptId(req.zgId(), currentUser.getId());
            if (exists) {
                throw new BusinessException(ErrorCode.ZGID_EXISTS);
            }
        }

        // 更新
        User patch = getUser(req, currentUser);
        userMapper.updateProfile(patch);
        // 更新后回读，保证返回数据为最新快照
        User updated = userMapper.findById(userId);
        return toResponse(updated);
    }

    /**
     * 更新用户头像 URL。
     *
     * <p>头像文件上传由上层完成，此处只负责将 URL 写入用户资料。</p>
     *
     * @param userId 当前登录用户 ID
     * @param avatarUrl 头像 URL（通常来自对象存储上传返回）
     * @return 更新后的个人资料响应
     */

    @Transactional
    public ProfileResponse updateAvatar(long userId, String avatarUrl) {
        userService.findById(userId).orElseThrow(()-> new BusinessException(ErrorCode.IDENTIFIER_NOT_FOUND, "用户不存在"));

        // 仅更新头像字段
        User patch = new User();
        patch.setId(userId);
        patch.setAvatar(avatarUrl);
        userMapper.updateProfile(patch);

        // 更新后回读，保证返回最新头像地址
        User updated = userMapper.findById(userId);
        return toResponse(updated);
    }

    // 保存非空字段到user中
    private static User getUser(ProfilePatchRequest req, User current) {
        User patch = new User();
        patch.setId(current.getId());
        if (req.nickname() != null) {
            patch.setNickname(req.nickname().trim());
        }
        if (req.bio() != null) {
            patch.setBio(req.bio().trim());
        }
        if (req.gender() != null) {
            patch.setGender(req.gender().trim().toUpperCase());
        }
        if (req.birthday() != null) {
            patch.setBirthday(req.birthday());
        }
        if (req.zgId() != null) {
            patch.setZgId(req.zgId().trim());
        }
        if (req.school() != null) {
            patch.setSchool(req.school().trim());
        }
        if (req.tagJson() != null) {
            patch.setTagsJson(req.tagJson());
        }
        return patch;
    }

    // 将用户对象映射为外部响应的DTO：ProfileResponse
    private ProfileResponse toResponse(User user) {
        return new ProfileResponse(
                user.getId(),
                user.getNickname(),
                user.getAvatar(),
                user.getBio(),
                user.getZgId(),
                user.getGender(),
                user.getBirthday(),
                user.getSchool(),
                user.getPhone(),
                user.getEmail(),
                user.getTagsJson()
        );
    }
}
