package com.mitp.pad;

import java.io.BufferedReader;
import java.io.InputStreamReader;

/**
 * root 后台注入进程。由 InjectorClient 以 app_process 启动，stdin/stdout 走管道。
 * 协议每行一条：D x y 按下 / M x y 移动 / U x y 抬起。
 */
public final class InjectorMain {

    public static void main(String[] args) {
        System.out.println("OK");
        System.out.flush();
        BufferedReader r = new BufferedReader(new InputStreamReader(System.in));
        while (true) {
            try {
                String line = r.readLine();
                if (line == null) return; // app 侧断开，本进程退出
                if (line.length() < 2) continue;
                char op = line.charAt(0);
                String[] p = line.substring(1).trim().split(" ");
                int action = op == 'D' ? 0 : op == 'U' ? 1 : 2;
                InjectorCore.touch(action, Float.parseFloat(p[0]), Float.parseFloat(p[1]));
            } catch (Exception e) {
                System.out.println("ERR " + e);
                System.out.flush();
            }
        }
    }
}
