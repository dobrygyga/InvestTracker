package investtracker;

import java.util.*;

/** Evidence local to one order. A menu value is cumulative, a receipt is incremental.
 * Neither elapsed time nor reloading creates credit for another money transfer. */
final class ClaimLedger {
    record Receipt(int quantity,double amount,long time,String raw,boolean estimated,Double gross) {
        static Receipt of(OrderParser.Event e,long time){
            double amount=e.buy()?e.purchaseCost():e.coins();
            boolean exact=e.moneyPrecision()==OrderParser.Precision.EXACT||e.buy()&&e.price()>0;
            Double gross=!e.buy()&&e.price()>0?e.quantity()*e.price():null;
            return new Receipt(e.quantity(),amount,time,e.numbers()==null?null:e.numbers().coins(),!exact,gross);
        }
        boolean valid(){return quantity>0&&amount>0&&amount<1e15&&time>=0;}
    }
    int credit;
    long creditSince;
    final Set<Integer> sizes=new HashSet<>();
    final List<Receipt> pending=new ArrayList<>();
    ClaimLedger copy(){
        ClaimLedger c=new ClaimLedger();
        c.credit=credit;c.creditSince=creditSince;
        c.sizes.addAll(sizes);c.pending.addAll(pending);
        return c;
    }
    boolean valid(int quantity,int known){
        return credit>=0&&credit<=known&&creditSince>=0&&!sizes.contains(null)
                &&sizes.stream().allMatch(n->n>0&&n<=quantity)
                &&pending.stream().allMatch(r->r.valid()&&sizes.contains(r.quantity));
    }
    void observe(int previous,int total,long now){
        if(total<=previous)return;
        if(credit==0)creditSince=now;
        credit+=total-previous;
    }
    boolean covers(int amount){return credit>=amount;}
    boolean accept(Receipt r){
        if(!covers(r.quantity)&&sizes.contains(r.quantity)){
            if(pending.stream().noneMatch(v->v.quantity==r.quantity))pending.add(r);
            return false;
        }
        sizes.add(r.quantity);
        if(covers(r.quantity))credit-=r.quantity;
        return true;
    }
    // Resolve only a unique explanation of the new cumulative increment.
    Receipt resolve(){
        Receipt match=null;
        for(Receipt r:pending)if(covers(r.quantity)){
            if(match!=null)return null;
            match=r;
        }
        if(match!=null){credit-=match.quantity;pending.remove(match);}
        return match;
    }
}
