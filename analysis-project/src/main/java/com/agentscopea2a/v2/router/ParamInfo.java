package com.agentscopea2a.v2.router;

/**
 * params_schema 元素镜像（DirectSkillExecutor.ParamSpec 为 skills 包私有，跨包只读复制，
 * D-3 裁剪原则：不改动既有包可见性）。
 */
public record ParamInfo(String name, boolean required, String type) {
}
