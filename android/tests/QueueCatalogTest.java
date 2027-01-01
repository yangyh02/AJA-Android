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
        QueueCatalog.apply(jobs,0,daily);
        QueueCatalog.apply(jobs,0,daily);
        expect(jobs,1,0,9,6,2,5,4,10,12,13,7);
        QueueCatalog.apply(jobs,1,new boolean[]{true,true});
        QueueCatalog.apply(jobs,3,new boolean[]{true});
        expect(jobs,1,0,9,6,2,5,4,10,12,13,8,11,3,7);
        Arrays.fill(daily,false);
        daily[1]=true;
        QueueCatalog.apply(jobs,0,daily);
        expect(jobs,0,8,11,3,7);
        if (QueueCatalog.count(jobs,0)!=1) throw new AssertionError();
        QueueCatalog.apply(jobs,1,new boolean[2]);
        expect(jobs,0,3,7);
        System.out.println("Queue catalog passed");
    }
}
