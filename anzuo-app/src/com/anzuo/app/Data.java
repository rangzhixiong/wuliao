package com.anzuo.app;

import java.util.ArrayList;
import java.util.List;

/** 内置的 12 条基底内容：等同于创世块里带的内容，所有设备完全一致 */
public class Data {

    /** 固定基准时间：基底必须每台设备都一样，否则事件投影出来的数字对不上 */
    private static final long BASE = 1763740800000L;   // 2026-11-22 00:00 (UTC+8)

    private static Model.Content c(String id, String title, String source, String body,
                                  int label, int hoursAgo, int confirm, int doubt, int rebut, int sample) {
        Model.Content x = new Model.Content();
        x.id = id;
        x.title = title;
        x.source = source;
        x.body = body;
        x.label = label;
        x.time = BASE - hoursAgo * 3600_000L;
        x.confirm = confirm;
        x.doubt = doubt;
        x.rebut = rebut;
        x.sample = sample;
        return x;
    }

    public static List<Model.Content> seed() {
        List<Model.Content> l = new ArrayList<Model.Content>();

        Model.Content a = c("c001", "深海探测器在 3200 米热泉区拍到新的化能生态系统", "科学纪要",
                "探测器在东亚某海沟的热液喷口附近记录了以硫化物为能量来源的管虫群落，样本已带回实验室。"
                        + "同批数据由三条独立科考船交叉验证，位置、深度、物种计数一致。", 0, 3, 148, 12, 3, 200);
        a.list.add(new Model.Comment("海风", "三条船的数据能对得上，这才叫多方证实。", a.time + 600_000, 4));
        a.list.add(new Model.Comment("观察者A", "希望能公开原始影像。", a.time + 900_000, 2));
        l.add(a);

        Model.Content b = c("c002", "某高校团队宣布复现室温超导，第三方复核未通过", "学术观察",
                "该团队称在 1 个大气压、297K 下观测到零电阻。两个独立实验室按同一流程复核，"
                        + "均未复现，其中一个实验室指出原始样品的电极接触存在疑点。", 3, 9, 41, 30, 126, 200);
        b.list.add(new Model.Comment("材料民工", "复现失败两次，基本可以下结论了。", b.time + 300_000, 9));
        b.list.add(new Model.Comment("路过的猫", "原始数据还是应该公开。", b.time + 700_000, 3));
        l.add(b);

        Model.Content cc = c("c003", "地铁 3 号线延长段开通首日客流超设计预期", "城市观察",
                "运营方通报首日进出站客流 26.4 万人次，为设计预测的 1.3 倍。数字由运营方单独发布，"
                        + "尚无第三方核对。", 1, 6, 22, 16, 2, 200);
        cc.list.add(new Model.Comment("通勤族", "我就在现场，人确实多得离谱。", cc.time + 400_000, 12));
        l.add(cc);

        Model.Content d = c("c004", "研究称每日步行 8000 步与心血管风险下降相关", "健康前沿",
                "一项覆盖 4.2 万人的队列研究给出相关性结论。作者本人提示：观察性研究不能证明因果，"
                        + "且样本以城市中老年为主。", 2, 20, 63, 44, 18, 200);
        d.list.add(new Model.Comment("跑步的鱼", "相关不等于因果，这点作者自己都说了。", d.time + 500_000, 7));
        d.list.add(new Model.Comment("老王", "那到底走多少步？", d.time + 800_000, 2));
        l.add(d);

        Model.Content e = c("c005", "台风路径模型升级，72 小时预报误差缩小约三成", "气象简报",
                "新版集合预报把 72 小时路径平均误差从 96 公里降到 67 公里。三个独立气象机构用同一历史样本回算，"
                        + "结果互相吻合。", 0, 12, 87, 9, 1, 200);
        l.add(e);

        Model.Content f = c("c006", "某品牌电动车宣布召回 1.2 万辆", "行业速递",
                "公告称因电池管理软件在低温下可能误判电量，将 OTA 升级。数量与车型由厂家单方披露。", 1, 15, 18, 25, 4, 200);
        f.list.add(new Model.Comment("车主甲", "我的车收到推送了，确实有这回事。", f.time + 600_000, 6));
        l.add(f);

        Model.Content g = c("c007", "南极海冰范围连续第三年低于同期均值", "地球数据",
                "卫星微波遥测显示 2 月最小范围比 1991—2020 年均值低约 1.9 个标准差。美、欧、日三套独立数据集结论一致。",
                0, 26, 132, 14, 6, 200);
        l.add(g);

        Model.Content h = c("c008", "网传「AI 一周治愈近视」被多方质疑", "事实核查",
                "帖文宣称某种训练程序可在 7 天内让裸眼视力恢复到 1.0。多位眼科医生指出，"
                        + "轴性近视的眼轴变化不可逆，帖子引用的「临床试验」查无此文。", 3, 31, 55, 21, 167, 200);
        h.list.add(new Model.Comment("验光师", "眼轴不会因为看屏幕训练变短，这是常识。", h.time + 200_000, 23));
        l.add(h);

        Model.Content i = c("c009", "老旧小区加装电梯补贴细则公布", "民生通告",
                "文件提到按楼层分摊、上限 20 万元，但未说明资金来源与申请时限，多个街道表示尚未接到执行口径。", 4, 40, 12, 38, 3, 200);
        i.list.add(new Model.Comment("六楼住户", "先说要自己垫多少吧。", i.time + 300_000, 8));
        l.add(i);

        Model.Content j = c("c010", "国产大模型在数学推理基准上超过人类平均分", "技术观察",
                "某榜单显示该模型在同一套 500 题上得分高于人类对照组均值。质疑集中在：题目是否在训练集中、"
                        + "人类对照组是否限时。", 2, 48, 74, 58, 31, 200);
        j.list.add(new Model.Comment("跑分党", "先把训练集污染查清楚。", j.time + 400_000, 15));
        l.add(j);

        Model.Content k = c("c011", "考古队在西域发现唐代驿站遗址", "考古现场",
                "出土筒瓦、陶片与一枚残破铜印，初步判断为驿站。年代测定与释读尚未完成，仅有一支考古队作业。", 1, 55, 31, 27, 5, 200);
        k.list.add(new Model.Comment("历史系学生", "铜印上的字才是关键，等释读。", k.time + 500_000, 4));
        l.add(k);

        Model.Content m = c("c012", "某地试点四天工作制，半年后产出未下降", "社会实验",
                "参与企业 18 家、员工 640 人，产出指标与对照组持平，离职率下降。对照组选择方式未公开，"
                        + "参与企业为自愿报名。", 2, 62, 46, 51, 12, 200);
        m.list.add(new Model.Comment("打工人", "自愿报名的企业本来效率就高吧。", m.time + 300_000, 19));
        l.add(m);

        return l;
    }
}
