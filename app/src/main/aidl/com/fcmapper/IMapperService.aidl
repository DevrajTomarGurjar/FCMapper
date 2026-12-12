package com.fcmapper;

interface IMapperService {
    void destroy() = 16777114;
    void updateConfig(
        float lsX, float lsY, float lsRadius,
        float aX, float aY,
        float bX, float bY,
        float xX, float xY,
        float yX, float yY,
        float swipeDist
    ) = 1;
    void setActive(boolean active) = 2;
    String getControllerStatus() = 3;
}
