package ru.drivecopilot.mobile;

import java.time.LocalDate;

/** Reproducible JVM checks. Uses the same arithmetic as the Android ledger. */
public final class DriverFinanceRegression {
    private static void equal(Object expected,Object actual) {
        if(!java.util.Objects.equals(expected,actual))
            throw new AssertionError("Expected "+expected+", got "+actual);
    }

    public static void main(String[] args) {
        LocalDate day=LocalDate.of(2026,12,3);
        DriverFinance.Report report=new DriverFinance.Report(day.minusDays(1),day);
        DriverFinance.Day today=report.days.get(day);
        equal(null,report.averageFare());
        equal(null,report.expenses());
        equal(null,DriverFinance.expense(""));
        equal(0L,DriverFinance.expense("0"));
        equal(123450L,DriverFinance.expense("1\u202f234,50"));
        equal(102L,DriverFinance.expense("1.02"));
        for(String invalid:new String[]{"1000000.01","12.003","-2","NaN","1e3"}){
            try{
                DriverFinance.expense(invalid);
                throw new AssertionError("Expense accepted: "+invalid);
            }catch(IllegalArgumentException expected){}
        }

        today.addRide(52550L,2000L,1000L,2000L);
        report.completedTimes.add(1_200_000L);
        report.workingTimes.add(new long[]{0L,1_800_000L});
        equal(52550L,report.gross());
        equal(2000L,report.expenses());
        equal(52550L,report.averageFare());
        equal(105100L,report.perHour());
        equal(17517L,report.perKilometer());
        today.entered.put(DriverFinance.Cost.COMMISSION,0L);
        today.entered.put(DriverFinance.Cost.FUEL,7550L);
        equal(7550L,report.expenses());
        equal(0L,report.cost(DriverFinance.Cost.COMMISSION));
        equal(null,report.cost(DriverFinance.Cost.REPAIR));
        equal(1,report.rideDaysWithExpenses());

        DriverFinance.Day prior=report.days.get(day.minusDays(1));
        prior.addRide(40000L,null,null,2000L);
        report.completedTimes.add(-2L);
        equal(null,report.perKilometer());
        equal(null,report.perHour());
        equal(46275L,report.averageFare());
        System.out.println("PASS: monetary precision, missing estimates, expenses, route and time coverage");
    }
}
