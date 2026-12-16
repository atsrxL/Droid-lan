package net.droidlan;

import static net.droidlan.HomeNetwork.State;

/** Decisions are per user-started session. No reconnect intent is saved across sessions. */
final class HomePolicy {
    enum Action { WAIT, CONNECT, STAY, PAUSE, FINISH, BLOCK }
    static State classify(HomeNetwork saved,String wifi,String tunnel,HomeNetwork live){
        if(saved!=null&&saved.matches(live))return State.HOME;
        if(HomeNetwork.overlaps(wifi,tunnel)||saved!=null&&HomeNetwork.overlaps(wifi,saved.network)){
            if(saved!=null&&saved.network.equals(wifi)&&live==null)return State.UNKNOWN;
            return State.CONFLICT;
        }
        return saved==null?State.OFF:State.AWAY;
    }
    static Action decide(State state,boolean running,boolean paused,boolean resume,boolean internet){
        if(state==State.CHECKING)return Action.WAIT;
        if(state==State.HOME)return resume?Action.PAUSE:Action.FINISH;
        if(state==State.CONFLICT||state==State.UNKNOWN)return paused?Action.WAIT:Action.BLOCK;
        if(running)return Action.STAY;
        if(paused&&!internet)return Action.WAIT;
        return Action.CONNECT;
    }
}
