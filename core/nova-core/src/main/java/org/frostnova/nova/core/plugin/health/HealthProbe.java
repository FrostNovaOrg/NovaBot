package org.frostnova.nova.core.plugin.health;

/**
 * 健康探针
 * <p>
 * 各模块实现本接口并注册为 Bean 即可把自身的健康状况汇入统一视图，供配置界面的运行状态页、
 * 健康检查接口与告警共用，无需核心反向依赖各插件。
 * <p>
 * 探针会在界面刷新时被同步调用，因此实现必须是<b>廉价且不阻塞</b>的：只读取已有的内存状态，
 * 不要在其中发起网络请求。需要网络探测的检查应由各模块自行定时执行并缓存结果，探针只负责读取。
 */
public interface HealthProbe {
    /**
     * 探针名称，展示在界面上，例如「哔哩哔哩登录」
     * @return 探针名称
     */
    String name();

    /**
     * 读取当前健康状况
     * @return 健康状况
     */
    HealthStatus check();

    /** 控制台可显示仅供登录用户查看的备注等内容。 */
    default HealthStatus checkForConsole() {
        return check();
    }

    /** 定时告警检查可先刷新本地状态，再返回供界面读取的结果。 */
    default HealthStatus checkForAlert() {
        return check();
    }

    /** 停用后重新启用时更换此值，告警监控可丢弃上一次启用期间的状态。 */
    default long activationVersion() {
        return 0;
    }

    /** 本探针的告警不能发往的推送平台。 */
    default String excludedAlertPlatform() {
        return null;
    }

    /**
     * 当前是否启用。停用时从状态页和告警检查中略过。
     * @return 启用时返回 true
     */
    default boolean active() {
        return true;
    }

    /**
     * 展示顺序，数值小的排在前面
     * @return 展示顺序
     */
    default int order() {
        return 100;
    }

    /**
     * 所属范围，决定该探针出现在配置界面的哪个页签
     * <p>
     * 由探针自己声明而非界面按名称硬编码分类：否则插件新增探针后，界面要跟着改一版才认得它。
     * 总览页展示各范围中已启用的探针。
     * @return 所属范围
     */
    default Scope scope() {
        return Scope.SYSTEM;
    }

    /** 返回由本探针驱动的连接卡页标识。 */
    default String card() {
        return null;
    }

    /**
     * 本探针量的是不是「账号登录态」
     * <p>
     * 登录掉了与别的异常不是一回事：别的异常多半会自己恢复，而登录失效要人去扫码，
     * 不去就一直不好。时间线因此把它单列一类，好让使用者一眼看见「这条要我动手」。
     * <p>
     * 由探针自己声明而不是让调用方按名字认：按名字认的判据在探针改个显示名的那天
     * 静默失效，失效方向还是「从此再也认不出登录失效」。
     * @return 量的是登录态时返回 true
     */
    default boolean loginState() {
        return false;
    }

    /**
     * 探针所属范围
     */
    enum Scope {
        /**
         * 机器人（QQ 侧）连接相关
         */
        BOT,

        /**
         * 直播平台账号与连接相关
         */
        PLATFORM,

        /**
         * 不属于上述任一侧的系统整体状况
         */
        SYSTEM
    }
}
