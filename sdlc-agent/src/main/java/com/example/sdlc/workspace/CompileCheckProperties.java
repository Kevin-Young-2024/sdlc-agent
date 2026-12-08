package com.example.sdlc.workspace;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * 自审阶段的编译校验白名单。
 *
 * 这里配的是管理员可信的命令模板，模型既看不到也改不了；模型只能改文件，
 * 不能指定"编译命令"。没有命中任何一条时直接跳过，不执行任何外部程序。
 */
@Component
@ConfigurationProperties(prefix = "app.code-review.compile")
public class CompileCheckProperties {

    /** 总开关 */
    private boolean enabled = true;

    /** 单条命令超时（秒） */
    private int timeoutSeconds = 180;

    /** 失败信息里保留的最大输出字符数 */
    private int maxOutputChars = 4000;

    private List<Command> commands = new ArrayList<>();

    public static class Command {
        /** 沙箱根目录下存在该文件时才考虑这条命令 */
        private String marker = "";
        /** 参数列表，直接交给 ProcessBuilder，不经过 shell */
        private List<String> args = new ArrayList<>();
        /** 改动文件命中这些后缀才触发；为空表示任意改动都触发 */
        private List<String> triggers = new ArrayList<>();

        public String getMarker() { return marker; }
        public void setMarker(String marker) { this.marker = marker; }
        public List<String> getArgs() { return args; }
        public void setArgs(List<String> args) { this.args = args == null ? new ArrayList<>() : args; }
        public List<String> getTriggers() { return triggers; }
        public void setTriggers(List<String> triggers) { this.triggers = triggers == null ? new ArrayList<>() : triggers; }
    }

    public boolean isEnabled() { return enabled; }
    public void setEnabled(boolean enabled) { this.enabled = enabled; }
    public int getTimeoutSeconds() { return timeoutSeconds; }
    public void setTimeoutSeconds(int timeoutSeconds) { this.timeoutSeconds = timeoutSeconds; }
    public int getMaxOutputChars() { return maxOutputChars; }
    public void setMaxOutputChars(int maxOutputChars) { this.maxOutputChars = maxOutputChars; }
    public List<Command> getCommands() { return commands; }
    public void setCommands(List<Command> commands) { this.commands = commands == null ? new ArrayList<>() : commands; }
}
