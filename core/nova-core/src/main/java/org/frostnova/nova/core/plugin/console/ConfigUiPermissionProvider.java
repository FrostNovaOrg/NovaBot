package org.frostnova.nova.core.plugin.console;

import org.frostnova.nova.core.config.ui.ConfigUiAccess;
import org.frostnova.nova.core.config.ui.ConfigUiMemberBodyAdvice;

import java.util.List;
import java.util.Set;

/**
 * 插件给自己的控制台接口申报访问权限
 * <p>
 * 控制台的每个接口（路径在 {@code /config} 之下）对成员开放到哪一步，按「方法 + Spring 选中的路径模式」
 * 查一张表来定。核心只登记它自己的接口；插件实现本接口并注册为 Bean，申报<b>它自己</b>提供的接口，
 * 启动时与核心那一张合成一张，拦截器与请求体核查都照合成后的这一张判。插件拿掉时，它的接口与申报一起不在。
 * <p>
 * <b>没申报的接口只给管理员</b>，成员一律 403：新接口忘了申报，结果是成员用不了，而不是成员碰到了不该碰的。
 * 管理员不受这张表限制。未登录的请求不论申报成哪一档都是 401——未登录可用的那几条（登录、登录状态之类）
 * 只在核心里，插件申报不了。
 *
 * <h2>四种访问档</h2>
 * <ul>
 *   <li>{@link Access#EVERYONE EVERYONE}：登录了的成员都能用，返回给谁都一样。
 *       只放不涉及具体主播、也不改实例的东西，例如一份选项清单。</li>
 *   <li>{@link Access#FILTERED FILTERED}：成员能用，但<b>「只返回这位成员该看到的」由接口自己负责，核心不替它过滤</b>。
 *       核心对这一档的判法与 EVERYONE 完全相同：放行，内容原样交出去。接口要自己认出当前账号
 *       （{@link ConfigUiAccess#member}、请求上的 {@link ConfigUiAccess#ACCOUNT}），只交出这位成员名下主播的那一部分；
 *       没做这一步就标 FILTERED，等于把全部内容交给每一位成员。</li>
 *   <li>{@link Access#STREAMER STREAMER}：只对某一位主播操作的接口。核心按申报的主播取法取出这次要碰的主播，
 *       是这位成员名下的才放行；不是、取不出或格式不对，一律回 404「没有这位主播」，与真没有这位主播一模一样，
 *       不让人借此探出别人的主播。这一档必须带一种主播取法。</li>
 *   <li>{@link Access#ADMIN ADMIN}：只给管理员，成员 403。效果与不申报相同；写出来是为了让本插件的接口清单完整。</li>
 * </ul>
 *
 * <h2>主播取法（只有 STREAMER 档带）</h2>
 * <ul>
 *   <li>{@link Subject#PATH PATH}：路径变量 {@code {platform}} 与 {@code {uid}}，路径模式里两个都得有。</li>
 *   <li>{@link Subject#QUERY QUERY}：查询参数 {@code platform} 与 {@code uid}。</li>
 *   <li>{@link Subject#LOOKUP LOOKUP}、{@link Subject#SUBSCRIPTION SUBSCRIPTION}、{@link Subject#PREVIEW PREVIEW}：
 *       主播在请求体里（依次读 {@code platform}+{@code uid}、{@code streamerUid}、{@code streamerPlatform}+{@code streamerUid}；
 *       PREVIEW 两项都不带时视为不针对任何主播，放行；SUBSCRIPTION 还要 {@code platform}+{@code num}
 *       是这位主播现在配着的群，不是的与主播不是本人的一样回 404）。请求体由 {@link ConfigUiMemberBodyAdvice} 核，
 *       它只认类型恰为 {@code JSONObject} 的 {@code @RequestBody} 参数，LOOKUP 与 SUBSCRIPTION 还要求这个参数必填。
 *       接口的请求体不是这样时启动失败——不许有「登记了按主播限制、实际没人核」的接口。</li>
 * </ul>
 *
 * <h2>只许发到这位主播自己的通道（{@link Permission#ownChannelOnly ownChannelOnly}）</h2>
 * 往某个推送通道发东西的接口（试发一份报告之类），除了主播是本人名下的，还要通道也是这位主播的。
 * 给申报加上这个标记（{@link Permission#toOwnChannelOnly()}），核心在放行成员之前再核一步：
 * 查询参数 {@code pushPlatform}（推送平台，例如 {@code qq-onebot}）、{@code type}
 * （通道类型的代码，即 {@link org.frostnova.nova.core.enums.PushTargetType} 的 {@code code}：好友 0、群 1）、
 * {@code num}（群号或好友号）合起来，必须是这位主播在推送配置里已保存的一个通道（主播或通道暂停的也算）。
 * 不是、缺了哪一个或格式不对，一律回 403「只能发送到这位主播自己的通道」。管理员不受这一步限制。
 * <p>
 * 这三个查询参数名是约定，接口要从同名参数读通道。标记只能加在按路径取主播（{@link Subject#PATH PATH}）的
 * STREAMER 档上，加在别处时这条申报被判为写错，启动失败。
 *
 * <h2>启动时的核对</h2>
 * <ul>
 *   <li>申报了核心表里已有的接口，或两处申报了同一个接口：启动失败，报错写明申报类与那一条。</li>
 *   <li>申报的路径在未登录可用的公开名单上：启动失败。插件的申报不能让一个接口变成未登录可用。</li>
 *   <li><b>只能申报自己的接口</b>：处理这条路径的控制器必须与申报类出自同一个程序包文件（从目录运行时是同一个类目录）。
 *       给别的插件的接口申报，启动失败，报错写明申报类、那一条与实际处理它的类。
 *       别处的控制器映射到已申报的路径上，同样启动失败，报错指向占了路径的那个处理类。</li>
 *   <li>核心表里登记的路径，处理它的也必须是核心自己的代码：插件的控制器在核心已登记的「方法 + 路径模式」上
 *       另加一个处理方法（哪怕带了 {@code params}、{@code headers} 这类附加条件），启动失败。</li>
 *   <li>申报的接口在运行中找不到（路径写错、接口已删）：告警写明是哪一条，不拦启动，这条申报不起作用。</li>
 *   <li>主播在请求体里、请求体却核不了：启动失败。</li>
 * </ul>
 */
public interface ConfigUiPermissionProvider {
    /**
     * 本插件各接口的访问权限
     * @return 申报清单，每个接口（方法 + 路径模式）一条；不可为 {@code null}
     */
    List<Permission> permissions();

    /**
     * 一条申报
     * @param method         HTTP 方法，大写，例如 {@code GET}；{@code HEAD} 按 {@code GET} 判，不单独申报
     * @param path           路径模式，与 {@code @*Mapping} 里写的相同、连同类上的前缀，例如 {@code /config/api/x/{num}}
     * @param access         访问档
     * @param subject        主播取法；只有 STREAMER 档带，其余为 {@link Subject#NONE NONE}
     * @param ownChannelOnly 还要核查询参数 {@code pushPlatform}、{@code type}、{@code num} 指的通道是这位主播的，
     *                       见接口说明里「只许发到这位主播自己的通道」；只能用在 STREAMER 档、按路径取主播的申报上
     */
    record Permission(String method, String path, Access access, Subject subject, boolean ownChannelOnly) {
        private static final Set<String> METHODS = Set.of("GET", "POST", "PUT", "PATCH", "DELETE");

        /** 不带通道标记的一条申报 */
        public Permission(String method, String path, Access access, Subject subject) {
            this(method, path, access, subject, false);
        }

        public Permission {
            if (method == null || !METHODS.contains(method)) {
                throw new IllegalArgumentException("「" + method + " " + path + "」的方法只能是 " + METHODS.stream().sorted().toList() + " 之一");
            }
            if (path == null || !(path.equals(ConsolePaths.BASE_PATH) || path.startsWith(ConsolePaths.BASE_PATH + "/"))) {
                throw new IllegalArgumentException("「" + method + " " + path + "」不在 " + ConsolePaths.BASE_PATH + " 之下，控制台的权限管不到它");
            }
            if (access == null || subject == null) {
                throw new IllegalArgumentException("「" + method + " " + path + "」缺访问档或主播取法");
            }
            if ((access == Access.STREAMER) == (subject == Subject.NONE)) {
                throw new IllegalArgumentException("「" + method + " " + path + "」：STREAMER 档必须带主播取法，其余各档不带（现为 "
                        + access + "/" + subject + "）");
            }
            if (subject == Subject.PATH && !(path.contains("{platform}") && path.contains("{uid}"))) {
                throw new IllegalArgumentException("「" + method + " " + path + "」按路径取主播，路径模式里却没有 {platform} 与 {uid}");
            }
            if (ownChannelOnly && !(access == Access.STREAMER && subject == Subject.PATH)) {
                throw new IllegalArgumentException("「" + method + " " + path + "」标了只许发到这位主播自己的通道，"
                        + "这个标记只能用在按路径取主播的 STREAMER 档上，核心要从路径里认出是哪位主播的通道（现为 "
                        + access + "/" + subject + "）");
            }
        }

        /**
         * 同一条申报，再要求查询参数指的通道是这位主播的
         * @return 带通道标记的一条
         * @throws IllegalArgumentException 本条不是按路径取主播的 STREAMER 档
         */
        public Permission toOwnChannelOnly() {
            return new Permission(method, path, access, subject, true);
        }

        public static Permission everyone(String method, String path) {
            return new Permission(method, path, Access.EVERYONE, Subject.NONE);
        }

        public static Permission filtered(String method, String path) {
            return new Permission(method, path, Access.FILTERED, Subject.NONE);
        }

        public static Permission streamer(String method, String path, Subject subject) {
            return new Permission(method, path, Access.STREAMER, subject);
        }

        public static Permission admin(String method, String path) {
            return new Permission(method, path, Access.ADMIN, Subject.NONE);
        }

        /** 表里的键：方法、空格、路径模式 */
        public String key() {
            return method + " " + path;
        }
    }
}
