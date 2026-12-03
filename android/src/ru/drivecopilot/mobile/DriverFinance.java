package ru.drivecopilot.mobile;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.NavigableMap;
import java.util.TreeMap;

/** Local ledger arithmetic. Monetary values are in kopecks, and null means unknown. */
final class DriverFinance {
    enum Cost { FUEL, COMMISSION, DEPRECIATION, REPAIR, OTHER }

    static final class Day {
        final LocalDate date;
        final EnumMap<Cost,Long> entered = new EnumMap<>(Cost.class);
        long gross, measuredCommission, distance;
        int trips;
        boolean hasMeasuredCommission, completeDistance = true;

        Day(LocalDate date) { this.date = date; }

        void addRide(long fare, Long commission, Long pickupMeters, Long tripMeters) {
            gross += fare;
            trips++;
            if (commission != null) {
                measuredCommission += commission;
                hasMeasuredCommission = true;
            }
            if (pickupMeters != null && tripMeters != null) distance += pickupMeters + tripMeters;
            else completeDistance = false;
        }

        Long cost(Cost cost) {
            Long manual = entered.get(cost);
            if (manual != null) return manual;
            return cost == Cost.COMMISSION && hasMeasuredCommission ? Long.valueOf(measuredCommission) : null;
        }

        Long expenses() {
            Long total = null;
            for (Cost cost : Cost.values()) {
                Long value = cost(cost);
                if (value != null) total = (total == null ? 0 : total) + value;
            }
            return total;
        }
    }

    static final class Report {
        final NavigableMap<LocalDate,Day> days = new TreeMap<>();
        final List<Long> completedTimes = new ArrayList<>();
        final List<long[]> workingTimes = new ArrayList<>();

        Report(LocalDate first, LocalDate last) {
            for (LocalDate day=first; !day.isAfter(last); day=day.plusDays(1)) days.put(day,new Day(day));
        }

        long gross() {
            long total=0;
            for (Day day : days.values()) total+=day.gross;
            return total;
        }

        Long cost(Cost cost) {
            Long total=null;
            for (Day day : days.values()) {
                Long value=day.cost(cost);
                if (value!=null) total=(total==null?0:total)+value;
            }
            return total;
        }

        Long expenses() {
            Long total=null;
            for (Day day : days.values()) {
                Long value=day.expenses();
                if (value!=null) total=(total==null?0:total)+value;
            }
            return total;
        }

        Long averageFare() { return rate(gross(), 1, completedTimes.size()); }

        Long perKilometer() {
            long distance=0;
            for (Day day : days.values()) {
                if (!day.completeDistance) return null;
                distance+=day.distance;
            }
            return rate(gross(), 1000, distance);
        }

        Long perHour() {
            long working=0;
            for (long[] interval : workingTimes) working+=interval[1]-interval[0];
            // A short shift would extrapolate a misleading hourly figure.
            if (working<15*60000L) return null;
            for (long ended : completedTimes) {
                boolean included=false;
                for (long[] interval : workingTimes) {
                    if (interval[0]<=ended && ended<=interval[1]) { included=true; break; }
                }
                if (!included) return null;
            }
            return rate(gross(), 3600000, working);
        }

        int rideDays() {
            int count=0;
            for (Day day : days.values()) if (day.trips>0) count++;
            return count;
        }

        int rideDaysWithExpenses() {
            int count=0;
            for (Day day : days.values()) if (day.trips>0 && !day.entered.isEmpty()) count++;
            return count;
        }
    }

    private static Long rate(long gross, int scale, long unit) {
        if (unit<=0) return null;
        return BigDecimal.valueOf(gross).multiply(BigDecimal.valueOf(scale))
            .divide(BigDecimal.valueOf(unit),0,RoundingMode.HALF_UP).longValueExact();
    }

    static Long expense(String value) {
        String input=value.trim().replace("\u00a0","").replace("\u202f","").replace(" ","");
        if (input.isEmpty()) return null;
        if (!input.matches("[0-9]{1,7}([.,][0-9]{1,2})?")) throw new IllegalArgumentException("Invalid expense");
        long result=new BigDecimal(input.replace(',','.')).movePointRight(2).longValueExact();
        if (result>100000000) throw new IllegalArgumentException("Expense above limit");
        return result;
    }
}
