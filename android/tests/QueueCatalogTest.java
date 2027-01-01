package io.github.yangyh02.aja;

import java.util.ArrayList;
import java.util.Arrays;

public class QueueCatalogTest {
    static void expect(ArrayList<Integer> jobs, Integer... order) {
        if (!Arrays.asList(order).equals(jobs)) throw new AssertionError(jobs.toString());
    }

    public static void main(String[] args) {
        long day = QueueCatalog.gameDay(86400000L - 1);
        long next = QueueCatalog.gameDay(86400000L);
        if (day != 0 || next != 1) throw new AssertionError("UTC midnight");
        ArrayList<Integer> fresh = QueueCatalog.onOpen("", -1, day, false);
        expect(fresh,1,0,9,6,2,5,4,10,12,13,7);
        int group = QueueCatalog.DAILY_ROW;
        expect(QueueCatalog.rows(fresh),group,7);
        expect(QueueCatalog.selection(fresh,group),1,0,9,6,2,5,4,10,12,13);
        expect(QueueCatalog.selection(fresh,-1),1,0,9,6,2,5,4,10,12,13,7);
        expect(QueueCatalog.selection(fresh,0),0);
        expect(QueueCatalog.selection(fresh,8));
        QueueCatalog.scanFirst(fresh);
        QueueCatalog.scanFirst(fresh);
        expect(fresh,3,1,0,9,6,2,5,4,10,12,13,7);
        expect(QueueCatalog.onOpen("flip,mail", day, day, false),8,0);
        expect(QueueCatalog.onOpen("", day, day, false));
        expect(QueueCatalog.onOpen("flip,mail", day, next, true),8,0);
        expect(QueueCatalog.onOpen("flip,mail", day, next, false),1,0,9,6,2,5,4,10,12,13,7);
        ArrayList<Integer> jobs=QueueCatalog.restore("phantom,normal,cycle,removed");
        expect(jobs,7);
        boolean[] daily=new boolean[10];
        Arrays.fill(daily,true);
        QueueCatalog.applyDaily(jobs,daily);
        QueueCatalog.applyDaily(jobs,daily);
        expect(jobs,1,0,9,6,2,5,4,10,12,13,7);
        QueueCatalog.toggleItem(jobs,8);
        expect(jobs,1,0,9,6,2,5,4,10,12,13,8,7);
        QueueCatalog.toggleItem(jobs,11);
        QueueCatalog.toggleItem(jobs,3);
        expect(jobs,1,0,9,6,2,5,4,10,12,13,8,11,3,7);
        Arrays.fill(daily,false);
        daily[1]=true;
        QueueCatalog.applyDaily(jobs,daily);
        expect(jobs,0,8,11,3,7);
        if (QueueCatalog.count(jobs,0)!=1) throw new AssertionError();
        QueueCatalog.toggleItem(jobs,8);
        expect(jobs,0,11,3,7);
        QueueCatalog.toggleItem(jobs,11);
        expect(jobs,0,3,7);
        if (!Arrays.equals(QueueCatalog.ITEMS[QueueCatalog.WEEKLY], new int[]{8,11}))
            throw new AssertionError("weekly category");
        ArrayList<Integer> weekly = QueueCatalog.restore("cycle");
        QueueCatalog.toggleItem(weekly,11);
        expect(weekly,11,7);
        QueueCatalog.toggleItem(weekly,8);
        expect(weekly,11,8,7);
        QueueCatalog.toggleItem(weekly,11);
        expect(weekly,8,7);
        QueueCatalog.toggleItem(weekly,7);
        expect(weekly,8);
        QueueCatalog.toggleItem(weekly,8);
        expect(weekly);
        expect(QueueCatalog.onOpen("chase",day,day,false),11);
        expect(QueueCatalog.onOpen("chase,flip,cycle",day,day,false),11,8,7);
        ArrayList<Integer> old = QueueCatalog.restore("scan,arena,chase,mail,cycle,friends,flip");
        expect(old,3,6,0,1,11,7,8);
        expect(QueueCatalog.rows(old),3,group,11,7,8);
        QueueCatalog.moveItem(old,group,1);
        expect(old,3,11,6,0,1,7,8);
        QueueCatalog.moveItem(old,11,1);
        expect(old,3,6,0,1,11,7,8);
        QueueCatalog.moveItem(old,6,-1);
        QueueCatalog.moveItem(old,1,1);
        expect(old,3,6,0,1,11,7,8);
        QueueCatalog.moveItem(old,1,-1);
        QueueCatalog.toggleItem(old,9);
        expect(old,3,9,6,1,0,11,7,8);
        expect(QueueCatalog.selection(old,group),9,6,1,0);
        QueueCatalog.moveItem(old,6,0);
        expect(old,3,9,1,0,11,7,8);
        QueueCatalog.moveItem(old,group,0);
        expect(old,3,11,7,8);
        expect(QueueCatalog.selection(old,group));
        QueueCatalog.toggleItem(old,9);
        expect(old,3,11,9,7,8);
        QueueCatalog.moveItem(old,group,1);
        QueueCatalog.toggleItem(old,4);
        expect(old,3,11,7,9,4,8);
        QueueCatalog.toggleItem(old,9);
        QueueCatalog.toggleItem(old,4);
        expect(QueueCatalog.rows(old),3,11,7,8);
        System.out.println("Queue catalog passed");
    }
}
