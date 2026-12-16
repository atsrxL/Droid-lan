    // Included only in a separate test APK. Render our own view tree without reading the screen.
    void preview(){
        try{
            Profile check=new Profile(this);
            check.generate();
            if(!Profile.validKey(check.publicKey()) || !Profile.validKey(check.secret()))throw new AssertionError();
            String[] sample={"example.com","", "51820","10.10.0.2","10.10.0.1","100","4789","1360"};
            System.arraycopy(sample,0,check.v,0,8);
            if(check.valid()) throw new AssertionError("missing key");
            String pub=check.publicKey();
            check.generate();
            check.v[1]=pub;
            if(!check.valid()) throw new AssertionError("valid profile");
            check.v[0]="host;id";
            if(check.valid()) throw new AssertionError("invalid host");
            check.v[0]="example.com";
            check.v[4]="10.10.0.2";
            if(check.valid()) throw new AssertionError("same IP");
            String[] names={"portrait","landscape","phone","form","logs","routing"};
            for(int i=0;i<names.length;i++){
                wide=i==1;small=i==2;
                int w=dp(wide?1186:small?360:743),h=dp(wide?693:small?780:1130);
                show(i==3?1:i==4?2:i==5?3:0);
                root.measure(View.MeasureSpec.makeMeasureSpec(w,View.MeasureSpec.EXACTLY),View.MeasureSpec.makeMeasureSpec(h,View.MeasureSpec.EXACTLY));
                root.layout(0,0,w,h);
                Bitmap b=Bitmap.createBitmap(w/2,h/2,Bitmap.Config.ARGB_8888);
                Canvas c=new Canvas(b);c.scale(.5f,.5f);root.draw(c);
                try(java.io.OutputStream out=openFileOutput(names[i]+".png",MODE_PRIVATE)){
                    b.compress(Bitmap.CompressFormat.PNG,100,out);
                }
                b.recycle();
            }
            testRouter(pub);
            testRoutes();
            testBackupDialog();
            android.util.Log.i("DroidPreview","OK - identity, wizard, routes, rules, toggles, backup prompt");
        } catch(Throwable e){android.util.Log.e("DroidPreview","Test failed",e);}
        finish();
    }
    private void testBackupDialog()throws Exception{
        java.lang.reflect.Field field=ProfileControls.class.getDeclaredField("active");
        field.setAccessible(true);
        profiles.file(ProfileControls.FULL,android.net.Uri.parse("content://preview/backup.dlan"));
        AlertDialog first=(AlertDialog)field.get(profiles);
        EditText password=firstPassword(first.getWindow().getDecorView());
        password.setText("test-only");
        profiles.detach();
        profiles.attach(this);
        AlertDialog next=(AlertDialog)field.get(profiles);
        if(first.isShowing()||next==first||!next.isShowing()||firstPassword(next.getWindow().getDecorView()).length()!=0)
            throw new AssertionError("backup prompt not restored with empty password");
        next.cancel();
        profiles.detach();
        profiles.attach(this);
        if(field.get(profiles)!=null)throw new AssertionError("cancelled dialog reopened");
    }
    private EditText firstPassword(View v){
        if(v instanceof EditText)return (EditText)v;
        if(v instanceof ViewGroup){
            ViewGroup parent=(ViewGroup)v;
            for(int i=0;i<parent.getChildCount();i++){
                EditText found=firstPassword(parent.getChildAt(i));
                if(found!=null)return found;
            }
        }
        return null;
    }
    private View findControl(View view,String name){
        if(view.isClickable()&&name.contentEquals(String.valueOf(view.getContentDescription())))return view;
        if(view instanceof EditText && String.valueOf(view.getContentDescription()).startsWith(name))return view;
        if((view.isClickable()||name.equals("{")) && view instanceof TextView && ((TextView)view).getText().toString().startsWith(name))return view;
        if(view instanceof ViewGroup){
            ViewGroup group=(ViewGroup)view;
            for(int i=0;i<group.getChildCount();i++){
                View result=findControl(group.getChildAt(i),name);
                if(result!=null)return result;
            }
        }
        return null;
    }
    private View control(String name){
        View view=findControl(root,name);
        if(view==null)throw new AssertionError("Missing view "+name);
        return view;
    }
    private void press(String name){
        if(!control(name).performClick()) throw new AssertionError("Button "+name);
    }
    private void testRoutes()throws Exception{
        show(0);
        if(findControl(root,"环境检测")!=null)throw new AssertionError("old toolbar action");
        openConnection();
        control("保存 WireGuard");
        if(page!=1)throw new AssertionError("gear");
        navigate(3);
        control("环境检测");
        if(!RouteRules.network(profile,this).equals("10.10.0.0/24"))throw new AssertionError("fixed WG");
        for(String mode:new String[]{"white","black"}){
            String data=RouteRules.payload(this,mode);
            if(!data.endsWith("\n.\n")||data.length()<30000)throw new AssertionError("rules "+mode);
            byte[] rules=Base64.getMimeDecoder().decode(data.substring(0,data.length()-3));
            if(!RouteRules.validRules(this,mode.equals("white")?RouteRules.CN:RouteRules.GFW,rules))
                throw new AssertionError("app UID validation "+mode);
        }
        for(int i=0;i<4;i++){
            String title=new String[]{"白名单模式","黑名单模式","全局模式","仅家庭网络"}[i];
            press("选择公网分流模式");
            if(!pressRow(sheet.getWindow().getDecorView(),title))throw new AssertionError("missing mode "+title);
            if(!RoutingPanel.modeName(new Profile(this)).equals(title))throw new AssertionError("mode not saved");
        }
        for(String label:new String[]{"代理全部 LAN","mDNS","SSDP","广播","其他多播"}){
            if(!pressRow(root,label))throw new AssertionError("missing toggle "+label);
        }
        Profile persisted=new Profile(this);
        if(!persisted.allLan||!persisted.mdns||!persisted.ssdp||!persisted.broadcast||!persisted.multicast)
            throw new AssertionError("switch persistence");
    }
    private boolean pressRow(View v,String label){
        if(v instanceof TextView&&label.contentEquals(((TextView)v).getText())){
            for(View cur=v;cur!=null;cur=cur.getParent() instanceof View?(View)cur.getParent():null)
                if(cur.isClickable())return cur.performClick();
        }
        if(v instanceof ViewGroup){
            ViewGroup group=(ViewGroup)v;
            for(int i=0;i<group.getChildCount();i++)if(pressRow(group.getChildAt(i),label))return true;
        }
        return false;
    }
    private void testRouter(String routerPublicKey){
        getSharedPreferences("router-wizard",MODE_PRIVATE).edit().clear().commit();
        show(1);
        inputs[0].setText("vpn.example.org");
        inputs[1].setText("");
        openRouter();
        ((EditText)control("路由器监听端口")).setText("51833");
        press("下一步");
        press("下一步");
        ((EditText)control("已有 LAN 网桥名")).setText("br-lan");
        ((EditText)control("接入 PVID")).setText("123");
        press("生成 CLI");
        String expected=((TextView)control("{")).getText().toString();
        if(!expected.contains("listen-port=51833")||!expected.contains("pvid=123")
                ||!expected.contains("bridge=\"br-lan\"")||!expected.contains(profile.publicKey()))
            throw new AssertionError("Unexpected CLI");
        press("稍后继续");
        openRouter();
        if(!expected.contentEquals(((TextView)control("{")).getText()))throw new AssertionError("resume");
        ((EditText)control("路由器 WireGuard 公钥")).setText(routerPublicKey);
        press("保存到平板");
        Profile saved=new Profile(this);
        if(!saved.valid()||!saved.v[0].equals("vpn.example.org")||!saved.v[1].equals(routerPublicKey)
                ||!saved.v[2].equals("51820"))throw new AssertionError("profile mismatch");
        show(1);openRouter();press("下一步");press("复用已有接口");press("下一步");press("生成 CLI");
        String existing=((TextView)control("{")).getText().toString();
        if(existing.contains("/interface/wireguard/add")||existing.contains("/ip/address/add")
                ||!existing.contains(routerPublicKey))throw new AssertionError("existing mode");
        press("稍后继续");
        openRouter("wg");press("下一步");press("生成 CLI");
        String wg=((TextView)control("{")).getText().toString();
        if(!wg.contains("/interface/wireguard/peers/add")||wg.contains("/interface/vxlan/"))
            throw new AssertionError("WG-only commands");
        press("稍后继续");
        openRouter("vx");press("下一步");press("生成 CLI");
        String vx=((TextView)control("{")).getText().toString();
        if(vx.contains("/interface/wireguard/peers/add")||!vx.contains("/interface/vxlan/add"))
            throw new AssertionError("VXLAN-only commands");
        press("稍后继续");
        inputs[0].setText("test.invalid");
        inputs[5].setText("1042");
        save("vx");
        Profile partial=new Profile(this);
        if(!partial.v[0].equals("vpn.example.org")||!partial.v[5].equals("1042")||!dirty())
            throw new AssertionError("cross-section write");
        save("wg");
        if(dirty()||!new Profile(this).v[0].equals("test.invalid"))
            throw new AssertionError("WireGuard save");
    }
